cmake_minimum_required(VERSION 3.6)

project(MaterialFiles C)

add_library(hiddenapi SHARED
        src/main/jni/hiddenapi.c)
target_compile_options(hiddenapi
        PRIVATE
        -Wall
        -Werror)

find_library(LOG_LIBRARY log)
add_library(syscall SHARED
        src/main/jni/syscall.c)
target_compile_options(syscall
        PRIVATE
        -Wall
        -Werror)
target_link_libraries(syscall
        PRIVATE
        ${LOG_LIBRARY})

# ---------- Third-party pure-C image compression libraries ----------

set(THIRD_PARTY_DIR src/main/jni/third_party)

add_library(imagequant STATIC
        ${THIRD_PARTY_DIR}/libimagequant/blur.c
        ${THIRD_PARTY_DIR}/libimagequant/kmeans.c
        ${THIRD_PARTY_DIR}/libimagequant/libimagequant.c
        ${THIRD_PARTY_DIR}/libimagequant/mediancut.c
        ${THIRD_PARTY_DIR}/libimagequant/mempool.c
        ${THIRD_PARTY_DIR}/libimagequant/nearest.c
        ${THIRD_PARTY_DIR}/libimagequant/pam.c
        ${THIRD_PARTY_DIR}/libimagequant/remap.c)
target_include_directories(imagequant
        PUBLIC
        ${THIRD_PARTY_DIR}/libimagequant)
target_compile_options(imagequant
        PRIVATE
        -O3
        -std=c99
        -fno-math-errno
        -funroll-loops)

add_library(png_static STATIC
        ${THIRD_PARTY_DIR}/libpng/png.c
        ${THIRD_PARTY_DIR}/libpng/pngerror.c
        ${THIRD_PARTY_DIR}/libpng/pngget.c
        ${THIRD_PARTY_DIR}/libpng/pngmem.c
        ${THIRD_PARTY_DIR}/libpng/pngpread.c
        ${THIRD_PARTY_DIR}/libpng/pngread.c
        ${THIRD_PARTY_DIR}/libpng/pngrio.c
        ${THIRD_PARTY_DIR}/libpng/pngrtran.c
        ${THIRD_PARTY_DIR}/libpng/pngrutil.c
        ${THIRD_PARTY_DIR}/libpng/pngset.c
        ${THIRD_PARTY_DIR}/libpng/pngtrans.c
        ${THIRD_PARTY_DIR}/libpng/pngwio.c
        ${THIRD_PARTY_DIR}/libpng/pngwrite.c
        ${THIRD_PARTY_DIR}/libpng/pngwtran.c
        ${THIRD_PARTY_DIR}/libpng/pngwutil.c)
target_include_directories(png_static
        PUBLIC
        ${THIRD_PARTY_DIR}/libpng)
target_compile_definitions(png_static
        PRIVATE
        PNG_ARM_NEON_OPT=0
        PNG_INTEL_SSE_OPT=0
        PNG_MIPS_MSA_OPT=0
        PNG_MIPS_MMI_OPT=0
        PNG_POWERPC_VSX_OPT=0
        PNG_LOONGARCH_LSX_OPT=0)
target_compile_options(png_static
        PRIVATE
        -O3)
target_link_libraries(png_static
        PUBLIC
        z)

add_library(mozjpeg STATIC
        ${THIRD_PARTY_DIR}/mozjpeg/jcapimin.c
        ${THIRD_PARTY_DIR}/mozjpeg/jcapistd.c
        ${THIRD_PARTY_DIR}/mozjpeg/jccoefct.c
        ${THIRD_PARTY_DIR}/mozjpeg/jccolor.c
        ${THIRD_PARTY_DIR}/mozjpeg/jcdctmgr.c
        ${THIRD_PARTY_DIR}/mozjpeg/jchuff.c
        ${THIRD_PARTY_DIR}/mozjpeg/jcext.c
        ${THIRD_PARTY_DIR}/mozjpeg/jcicc.c
        ${THIRD_PARTY_DIR}/mozjpeg/jcinit.c
        ${THIRD_PARTY_DIR}/mozjpeg/jcmainct.c
        ${THIRD_PARTY_DIR}/mozjpeg/jcmarker.c
        ${THIRD_PARTY_DIR}/mozjpeg/jcmaster.c
        ${THIRD_PARTY_DIR}/mozjpeg/jcomapi.c
        ${THIRD_PARTY_DIR}/mozjpeg/jcparam.c
        ${THIRD_PARTY_DIR}/mozjpeg/jcphuff.c
        ${THIRD_PARTY_DIR}/mozjpeg/jcprepct.c
        ${THIRD_PARTY_DIR}/mozjpeg/jcsample.c
        ${THIRD_PARTY_DIR}/mozjpeg/jctrans.c
        ${THIRD_PARTY_DIR}/mozjpeg/jdapimin.c
        ${THIRD_PARTY_DIR}/mozjpeg/jdapistd.c
        ${THIRD_PARTY_DIR}/mozjpeg/jdatadst.c
        ${THIRD_PARTY_DIR}/mozjpeg/jdatasrc.c
        ${THIRD_PARTY_DIR}/mozjpeg/jdcoefct.c
        ${THIRD_PARTY_DIR}/mozjpeg/jdcolor.c
        ${THIRD_PARTY_DIR}/mozjpeg/jddctmgr.c
        ${THIRD_PARTY_DIR}/mozjpeg/jdhuff.c
        ${THIRD_PARTY_DIR}/mozjpeg/jdicc.c
        ${THIRD_PARTY_DIR}/mozjpeg/jdinput.c
        ${THIRD_PARTY_DIR}/mozjpeg/jdmainct.c
        ${THIRD_PARTY_DIR}/mozjpeg/jdmarker.c
        ${THIRD_PARTY_DIR}/mozjpeg/jdmaster.c
        ${THIRD_PARTY_DIR}/mozjpeg/jdmerge.c
        ${THIRD_PARTY_DIR}/mozjpeg/jdphuff.c
        ${THIRD_PARTY_DIR}/mozjpeg/jdpostct.c
        ${THIRD_PARTY_DIR}/mozjpeg/jdsample.c
        ${THIRD_PARTY_DIR}/mozjpeg/jdtrans.c
        ${THIRD_PARTY_DIR}/mozjpeg/jerror.c
        ${THIRD_PARTY_DIR}/mozjpeg/jfdctflt.c
        ${THIRD_PARTY_DIR}/mozjpeg/jfdctfst.c
        ${THIRD_PARTY_DIR}/mozjpeg/jfdctint.c
        ${THIRD_PARTY_DIR}/mozjpeg/jidctflt.c
        ${THIRD_PARTY_DIR}/mozjpeg/jidctfst.c
        ${THIRD_PARTY_DIR}/mozjpeg/jidctint.c
        ${THIRD_PARTY_DIR}/mozjpeg/jidctred.c
        ${THIRD_PARTY_DIR}/mozjpeg/jquant1.c
        ${THIRD_PARTY_DIR}/mozjpeg/jquant2.c
        ${THIRD_PARTY_DIR}/mozjpeg/jutils.c
        ${THIRD_PARTY_DIR}/mozjpeg/jmemmgr.c
        ${THIRD_PARTY_DIR}/mozjpeg/jmemnobs.c
        ${THIRD_PARTY_DIR}/mozjpeg/jsimd_none.c)
target_include_directories(mozjpeg
        PUBLIC
        ${THIRD_PARTY_DIR}/mozjpeg)
target_compile_options(mozjpeg
        PRIVATE
        -O3)

find_library(JNIGRAPHICS_LIBRARY jnigraphics)
add_library(imagecompress SHARED
        src/main/jni/imagecompress.c)
target_compile_options(imagecompress
        PRIVATE
        -O3
        -Wall
        -Werror)
target_link_libraries(imagecompress
        PRIVATE
        imagequant
        png_static
        mozjpeg
        m
        ${JNIGRAPHICS_LIBRARY}
        ${LOG_LIBRARY})
