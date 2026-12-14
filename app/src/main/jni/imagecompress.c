/*
 * Native image compression bridge using MozJPEG, libimagequant, and libpng.
 */

#include <android/bitmap.h>
#include <android/log.h>
#include <jni.h>
#include <setjmp.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "jpeglib.h"
#include "libimagequant.h"
#include "png.h"

#define LOG_TAG "ImageCompressJNI"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

/* ---------- In-memory dynamic byte buffer for libpng ---------- */

typedef struct {
    uint8_t *data;
    size_t size;
    size_t capacity;
    bool failed;
} MemBuffer;

static void mem_buffer_init(MemBuffer *buf, size_t initial_cap) {
    buf->data = (uint8_t *)malloc(initial_cap);
    buf->size = 0;
    buf->capacity = buf->data ? initial_cap : 0;
    buf->failed = (buf->data == NULL);
}

static void mem_buffer_free(MemBuffer *buf) {
    free(buf->data);
    buf->data = NULL;
    buf->size = 0;
    buf->capacity = 0;
}

static void png_mem_write_cb(png_structp png_ptr, png_bytep data, png_size_t length) {
    MemBuffer *buf = (MemBuffer *)png_get_io_ptr(png_ptr);
    if (buf->failed) {
        png_error(png_ptr, "Out of memory");
        return;
    }
    if (buf->size + length > buf->capacity) {
        size_t new_cap = buf->capacity ? buf->capacity * 2 : 65536;
        while (new_cap < buf->size + length) {
            if (new_cap > (SIZE_MAX / 2)) {
                buf->failed = true;
                png_error(png_ptr, "Buffer overflow");
                return;
            }
            new_cap *= 2;
        }
        uint8_t *grown = (uint8_t *)realloc(buf->data, new_cap);
        if (!grown) {
            buf->failed = true;
            png_error(png_ptr, "Out of memory");
            return;
        }
        buf->data = grown;
        buf->capacity = new_cap;
    }
    memcpy(buf->data + buf->size, data, length);
    buf->size += length;
}

static void png_mem_flush_cb(png_structp png_ptr) {
    (void)png_ptr;
}

/* ---------- Custom MozJPEG error handler (longjmp instead of exit) ---------- */

typedef struct {
    struct jpeg_error_mgr pub;
    jmp_buf setjmp_buf;
} JpegErrorMgr;

static void jpeg_error_exit_cb(j_common_ptr cinfo) {
    JpegErrorMgr *err = (JpegErrorMgr *)cinfo->err;
    char msg[JMSG_LENGTH_MAX];
    (*cinfo->err->format_message)(cinfo, msg);
    LOGE("MozJPEG error: %s", msg);
    longjmp(err->setjmp_buf, 1);
}

static void jpeg_output_message_cb(j_common_ptr cinfo) {
    (void)cinfo;
}

/* ---------- Helper: copy RGBA pixels with optional unpremultiply ---------- */

static inline uint8_t unpremul_channel(uint8_t c, uint8_t a) {
    if (a == 0) return 0;
    if (a == 255) return c;
    uint32_t v = ((uint32_t)c * 255u + ((uint32_t)a >> 1)) / (uint32_t)a;
    return v > 255u ? 255u : (uint8_t)v;
}

static uint8_t *extract_straight_rgba(
    const uint8_t *pixels,
    uint32_t width,
    uint32_t height,
    uint32_t stride,
    bool premultiplied,
    bool *out_has_alpha,
    bool *out_is_gray
) {
    size_t row_bytes = (size_t)width * 4u;
    size_t total = row_bytes * (size_t)height;
    uint8_t *rgba = (uint8_t *)malloc(total);
    if (!rgba) return NULL;

    bool has_alpha = false;
    bool is_gray = true;

    for (uint32_t y = 0; y < height; ++y) {
        const uint8_t *src = pixels + (size_t)y * stride;
        uint8_t *dst = rgba + (size_t)y * row_bytes;
        if (!premultiplied) {
            memcpy(dst, src, row_bytes);
            for (uint32_t x = 0; x < width; ++x) {
                uint8_t r = dst[x * 4 + 0];
                uint8_t g = dst[x * 4 + 1];
                uint8_t b = dst[x * 4 + 2];
                uint8_t a = dst[x * 4 + 3];
                if (a < 255) has_alpha = true;
                if (is_gray && (r != g || g != b)) is_gray = false;
            }
        } else {
            for (uint32_t x = 0; x < width; ++x) {
                uint8_t r = src[x * 4 + 0];
                uint8_t g = src[x * 4 + 1];
                uint8_t b = src[x * 4 + 2];
                uint8_t a = src[x * 4 + 3];
                if (a == 255) {
                    dst[x * 4 + 0] = r;
                    dst[x * 4 + 1] = g;
                    dst[x * 4 + 2] = b;
                    dst[x * 4 + 3] = 255;
                } else {
                    has_alpha = true;
                    r = unpremul_channel(r, a);
                    g = unpremul_channel(g, a);
                    b = unpremul_channel(b, a);
                    dst[x * 4 + 0] = r;
                    dst[x * 4 + 1] = g;
                    dst[x * 4 + 2] = b;
                    dst[x * 4 + 3] = a;
                }
                if (is_gray && (r != g || g != b)) is_gray = false;
            }
        }
    }

    if (out_has_alpha) *out_has_alpha = has_alpha;
    if (out_is_gray) *out_is_gray = is_gray;
    return rgba;
}

static jbyteArray to_jbyte_array(JNIEnv *env, const uint8_t *data, size_t size) {
    if (!data || size == 0 || size > (size_t)INT32_MAX) return NULL;
    jbyteArray arr = (*env)->NewByteArray(env, (jsize)size);
    if (!arr) return NULL;
    (*env)->SetByteArrayRegion(env, arr, 0, (jsize)size, (const jbyte *)data);
    return arr;
}

/* ---------- 1. MozJPEG encoder ---------- */

JNIEXPORT jbyteArray JNICALL
Java_me_zhanghai_android_files_imagecompress_NativeImageCompressor_nativeEncodeJpeg(
    JNIEnv *env,
    jclass clazz,
    jobject bitmap,
    jint quality,
    jboolean subsample444,
    jint quantTable,
    jboolean premultiplied
) {
    (void)clazz;
    if (!bitmap) return NULL;

    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) {
        LOGE("AndroidBitmap_getInfo failed");
        return NULL;
    }
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || info.width == 0 || info.height == 0) {
        LOGE("Unsupported bitmap format=%d (%ux%u)", info.format, info.width, info.height);
        return NULL;
    }

    void *pixels = NULL;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels) {
        LOGE("AndroidBitmap_lockPixels failed");
        return NULL;
    }

    int q = quality < 1 ? 1 : (quality > 100 ? 100 : quality);
    int qt = (quantTable >= 0 && quantTable <= 5) ? quantTable : 3;

    struct jpeg_compress_struct cinfo;
    JpegErrorMgr jerr;
    unsigned char *out_buf = NULL;
    unsigned long out_size = 0;
    uint8_t *row_rgb = (uint8_t *)malloc((size_t)info.width * 3u);
    jbyteArray result = NULL;

    if (!row_rgb) {
        AndroidBitmap_unlockPixels(env, bitmap);
        return NULL;
    }

    cinfo.err = jpeg_std_error(&jerr.pub);
    jerr.pub.error_exit = jpeg_error_exit_cb;
    jerr.pub.output_message = jpeg_output_message_cb;

    if (setjmp(jerr.setjmp_buf)) {
        jpeg_destroy_compress(&cinfo);
        free(out_buf);
        free(row_rgb);
        AndroidBitmap_unlockPixels(env, bitmap);
        return NULL;
    }

    jpeg_create_compress(&cinfo);
    jpeg_mem_dest(&cinfo, &out_buf, &out_size);

    cinfo.image_width = info.width;
    cinfo.image_height = info.height;
    cinfo.input_components = 3;
    cinfo.in_color_space = JCS_RGB;

    /* MozJPEG defaults enable JCP_MAX_COMPRESSION (trellis + progressive scan opt + deringing) */
    jpeg_set_defaults(&cinfo);
    jpeg_c_set_int_param(&cinfo, JINT_BASE_QUANT_TBL_IDX, qt);
    /* force_baseline = TRUE matches PPDuck3 `-quant-baseline` */
    jpeg_set_quality(&cinfo, q, TRUE);
    cinfo.optimize_coding = TRUE;

    if (subsample444) {
        /* 4:4:4 chroma subsampling, matches PPDuck3 `-sample 1x1` */
        cinfo.comp_info[0].h_samp_factor = 1;
        cinfo.comp_info[0].v_samp_factor = 1;
    }

    jpeg_start_compress(&cinfo, TRUE);

    const uint8_t *base = (const uint8_t *)pixels;
    while (cinfo.next_scanline < cinfo.image_height) {
        const uint8_t *src = base + (size_t)cinfo.next_scanline * info.stride;
        for (uint32_t x = 0; x < info.width; ++x) {
            uint8_t r = src[x * 4 + 0];
            uint8_t g = src[x * 4 + 1];
            uint8_t b = src[x * 4 + 2];
            uint8_t a = src[x * 4 + 3];
            if (a == 255) {
                row_rgb[x * 3 + 0] = r;
                row_rgb[x * 3 + 1] = g;
                row_rgb[x * 3 + 2] = b;
            } else if (a == 0) {
                row_rgb[x * 3 + 0] = 255;
                row_rgb[x * 3 + 1] = 255;
                row_rgb[x * 3 + 2] = 255;
            } else if (premultiplied) {
                /* Composite premultiplied RGB onto white background */
                uint32_t inv_a = 255u - a;
                uint32_t ro = (uint32_t)r + inv_a;
                uint32_t go = (uint32_t)g + inv_a;
                uint32_t bo = (uint32_t)b + inv_a;
                row_rgb[x * 3 + 0] = ro > 255u ? 255u : (uint8_t)ro;
                row_rgb[x * 3 + 1] = go > 255u ? 255u : (uint8_t)go;
                row_rgb[x * 3 + 2] = bo > 255u ? 255u : (uint8_t)bo;
            } else {
                uint32_t inv_a = 255u - a;
                row_rgb[x * 3 + 0] = (uint8_t)(((uint32_t)r * a + 255u * inv_a + 127u) / 255u);
                row_rgb[x * 3 + 1] = (uint8_t)(((uint32_t)g * a + 255u * inv_a + 127u) / 255u);
                row_rgb[x * 3 + 2] = (uint8_t)(((uint32_t)b * a + 255u * inv_a + 127u) / 255u);
            }
        }
        JSAMPROW row_ptr[1] = { row_rgb };
        jpeg_write_scanlines(&cinfo, row_ptr, 1);
    }

    jpeg_finish_compress(&cinfo);
    jpeg_destroy_compress(&cinfo);

    result = to_jbyte_array(env, out_buf, (size_t)out_size);
    free(out_buf);
    free(row_rgb);
    AndroidBitmap_unlockPixels(env, bitmap);
    return result;
}

/* ---------- 2. libimagequant + libpng indexed PNG-8 encoder ---------- */

JNIEXPORT jbyteArray JNICALL
Java_me_zhanghai_android_files_imagecompress_NativeImageCompressor_nativeEncodePngQuant(
    JNIEnv *env,
    jclass clazz,
    jobject bitmap,
    jint minQuality,
    jint maxQuality,
    jint speed,
    jboolean premultiplied
) {
    (void)clazz;
    if (!bitmap) return NULL;

    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) {
        return NULL;
    }
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || info.width == 0 || info.height == 0) {
        return NULL;
    }

    void *pixels = NULL;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels) {
        return NULL;
    }

    uint8_t *rgba = extract_straight_rgba(
        (const uint8_t *)pixels, info.width, info.height, info.stride, premultiplied, NULL, NULL
    );
    AndroidBitmap_unlockPixels(env, bitmap);
    if (!rgba) return NULL;

    int min_q = minQuality < 0 ? 0 : (minQuality > 100 ? 100 : minQuality);
    int max_q = maxQuality < min_q ? min_q : (maxQuality > 100 ? 100 : maxQuality);
    int spd = speed < 1 ? 1 : (speed > 10 ? 10 : speed);

    liq_attr *attr = liq_attr_create();
    if (!attr) {
        free(rgba);
        return NULL;
    }
    liq_set_quality(attr, min_q, max_q);
    liq_set_speed(attr, spd);

    liq_image *liq_img = liq_image_create_rgba(attr, rgba, (int)info.width, (int)info.height, 0);
    if (!liq_img) {
        liq_attr_destroy(attr);
        free(rgba);
        return NULL;
    }

    liq_result *quant_res = NULL;
    liq_error qerr = liq_image_quantize(liq_img, attr, &quant_res);
    if (qerr != LIQ_OK || !quant_res) {
        /* LIQ_QUALITY_TOO_LOW matches pngquant exit status 99 -> caller falls back to lossless */
        liq_image_destroy(liq_img);
        liq_attr_destroy(attr);
        free(rgba);
        return NULL;
    }

    liq_set_dithering_level(quant_res, 1.0f);
    size_t npixels = (size_t)info.width * (size_t)info.height;
    uint8_t *indexed = (uint8_t *)malloc(npixels);
    if (!indexed) {
        liq_result_destroy(quant_res);
        liq_image_destroy(liq_img);
        liq_attr_destroy(attr);
        free(rgba);
        return NULL;
    }

    if (liq_write_remapped_image(quant_res, liq_img, indexed, npixels) != LIQ_OK) {
        free(indexed);
        liq_result_destroy(quant_res);
        liq_image_destroy(liq_img);
        liq_attr_destroy(attr);
        free(rgba);
        return NULL;
    }

    const liq_palette *pal = liq_get_palette(quant_res);
    png_color png_pal[256];
    png_byte trans[256];
    int num_trans = 0;
    for (unsigned int i = 0; i < pal->count && i < 256; ++i) {
        png_pal[i].red = pal->entries[i].r;
        png_pal[i].green = pal->entries[i].g;
        png_pal[i].blue = pal->entries[i].b;
        trans[i] = pal->entries[i].a;
        if (pal->entries[i].a < 255) {
            num_trans = (int)i + 1;
        }
    }

    int bit_depth = 8;
    if (pal->count <= 2) bit_depth = 1;
    else if (pal->count <= 4) bit_depth = 2;
    else if (pal->count <= 16) bit_depth = 4;

    MemBuffer out;
    mem_buffer_init(&out, 65536);

    png_structp png_ptr = png_create_write_struct(PNG_LIBPNG_VER_STRING, NULL, NULL, NULL);
    png_infop info_ptr = png_ptr ? png_create_info_struct(png_ptr) : NULL;
    jbyteArray result = NULL;

    if (png_ptr && info_ptr && !out.failed) {
        if (setjmp(png_jmpbuf(png_ptr)) == 0) {
            png_set_write_fn(png_ptr, &out, png_mem_write_cb, png_mem_flush_cb);
            png_set_compression_level(png_ptr, 9);
            png_set_filter(png_ptr, 0, PNG_FILTER_NONE);
            png_set_IHDR(
                png_ptr, info_ptr, info.width, info.height, bit_depth,
                PNG_COLOR_TYPE_PALETTE, PNG_INTERLACE_NONE,
                PNG_COMPRESSION_TYPE_DEFAULT, PNG_FILTER_TYPE_DEFAULT
            );
            png_set_PLTE(png_ptr, info_ptr, png_pal, (int)pal->count);
            if (num_trans > 0) {
                png_set_tRNS(png_ptr, info_ptr, trans, num_trans, NULL);
            }
            png_write_info(png_ptr, info_ptr);
            if (bit_depth < 8) {
                png_set_packing(png_ptr);
            }
            for (uint32_t y = 0; y < info.height; ++y) {
                png_write_row(png_ptr, indexed + (size_t)y * info.width);
            }
            png_write_end(png_ptr, NULL);
            result = to_jbyte_array(env, out.data, out.size);
        }
    }

    if (png_ptr) {
        png_destroy_write_struct(&png_ptr, info_ptr ? &info_ptr : NULL);
    }
    mem_buffer_free(&out);
    free(indexed);
    liq_result_destroy(quant_res);
    liq_image_destroy(liq_img);
    liq_attr_destroy(attr);
    free(rgba);
    return result;
}

/* ---------- 3. libpng optimized lossless encoder (auto RGB / Gray / RGBA) ---------- */

JNIEXPORT jbyteArray JNICALL
Java_me_zhanghai_android_files_imagecompress_NativeImageCompressor_nativeEncodePngLossless(
    JNIEnv *env,
    jclass clazz,
    jobject bitmap,
    jboolean premultiplied
) {
    (void)clazz;
    if (!bitmap) return NULL;

    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) {
        return NULL;
    }
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || info.width == 0 || info.height == 0) {
        return NULL;
    }

    void *pixels = NULL;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels) {
        return NULL;
    }

    bool has_alpha = false;
    bool is_gray = false;
    uint8_t *rgba = extract_straight_rgba(
        (const uint8_t *)pixels, info.width, info.height, info.stride,
        premultiplied, &has_alpha, &is_gray
    );
    AndroidBitmap_unlockPixels(env, bitmap);
    if (!rgba) return NULL;

    int color_type;
    size_t bpp;
    if (is_gray && !has_alpha) {
        color_type = PNG_COLOR_TYPE_GRAY;
        bpp = 1;
    } else if (is_gray && has_alpha) {
        color_type = PNG_COLOR_TYPE_GRAY_ALPHA;
        bpp = 2;
    } else if (!has_alpha) {
        color_type = PNG_COLOR_TYPE_RGB;
        bpp = 3;
    } else {
        color_type = PNG_COLOR_TYPE_RGBA;
        bpp = 4;
    }

    uint8_t *row_buf = (bpp < 4) ? (uint8_t *)malloc((size_t)info.width * bpp) : NULL;
    if (bpp < 4 && !row_buf) {
        free(rgba);
        return NULL;
    }

    MemBuffer out;
    mem_buffer_init(&out, 65536);

    png_structp png_ptr = png_create_write_struct(PNG_LIBPNG_VER_STRING, NULL, NULL, NULL);
    png_infop info_ptr = png_ptr ? png_create_info_struct(png_ptr) : NULL;
    jbyteArray result = NULL;

    if (png_ptr && info_ptr && !out.failed) {
        if (setjmp(png_jmpbuf(png_ptr)) == 0) {
            png_set_write_fn(png_ptr, &out, png_mem_write_cb, png_mem_flush_cb);
            png_set_compression_level(png_ptr, 9);
            png_set_filter(png_ptr, 0, PNG_ALL_FILTERS);
            png_set_IHDR(
                png_ptr, info_ptr, info.width, info.height, 8,
                color_type, PNG_INTERLACE_NONE,
                PNG_COMPRESSION_TYPE_DEFAULT, PNG_FILTER_TYPE_DEFAULT
            );
            png_write_info(png_ptr, info_ptr);

            size_t rgba_stride = (size_t)info.width * 4u;
            for (uint32_t y = 0; y < info.height; ++y) {
                const uint8_t *src = rgba + (size_t)y * rgba_stride;
                if (bpp == 4) {
                    png_write_row(png_ptr, (png_const_bytep)src);
                } else if (bpp == 3) {
                    for (uint32_t x = 0; x < info.width; ++x) {
                        row_buf[x * 3 + 0] = src[x * 4 + 0];
                        row_buf[x * 3 + 1] = src[x * 4 + 1];
                        row_buf[x * 3 + 2] = src[x * 4 + 2];
                    }
                    png_write_row(png_ptr, row_buf);
                } else if (bpp == 2) {
                    for (uint32_t x = 0; x < info.width; ++x) {
                        row_buf[x * 2 + 0] = src[x * 4 + 0];
                        row_buf[x * 2 + 1] = src[x * 4 + 3];
                    }
                    png_write_row(png_ptr, row_buf);
                } else {
                    for (uint32_t x = 0; x < info.width; ++x) {
                        row_buf[x] = src[x * 4 + 0];
                    }
                    png_write_row(png_ptr, row_buf);
                }
            }
            png_write_end(png_ptr, NULL);
            result = to_jbyte_array(env, out.data, out.size);
        }
    }

    if (png_ptr) {
        png_destroy_write_struct(&png_ptr, info_ptr ? &info_ptr : NULL);
    }
    mem_buffer_free(&out);
    free(row_buf);
    free(rgba);
    return result;
}
