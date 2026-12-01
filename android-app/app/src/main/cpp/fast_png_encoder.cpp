#include <jni.h>
#include <android/bitmap.h>
#include <png.h>
#include "display_p3_icc.h"

#include <cstddef>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <limits>

namespace {

enum Status : jint { ENCODED = 0, UNSUPPORTED = 1, CANCELLED = 2, FAILED = 3 };
enum ColorEncoding : jint { SRGB = 0, DISPLAY_P3 = 1 };
enum Counter : std::size_t {
    LOCKS, UNLOCKS, PNG_CREATED, PNG_DESTROYED, ROWS_WRITTEN, WRITE_CALLS,
    FORWARDED_BYTES, REJECTED_WRITES, GUARD_CHECKS, ALPHA_ROWS_SCANNED,
    ALLOCATIONS, FREES, COUNTER_COUNT
};
constexpr std::size_t SCRATCH_BYTES = 32 * 1024;
constexpr std::uint32_t ROW_BLOCK = 16;

// No C++ owning object is live across libpng's setjmp/longjmp boundary. The
// heap-owned POD context is also safe when libpng changes it before longjmp.
struct Context {
    JNIEnv* env;
    jobject bitmap;
    jobject output;
    jobject guard;
    jlongArray stats;
    jbyteArray scratch;
    jmethodID write_method;
    jmethodID guard_method;
    jclass cancelled_class;
    jthrowable original_exception;
    void* locked_pixels;
    bool pixels_locked;
    png_structp png;
    png_infop info;
    jint status;
    bool cancelled;
    jint color_encoding;
    jlong counters[COUNTER_COUNT];
    std::uint8_t* memory_output;
    std::size_t memory_capacity;
    std::size_t memory_written;
};

struct alignas(std::max_align_t) Allocation {
    std::size_t bytes;
};

void erase(void* address, std::size_t size) {
    volatile std::uint8_t* bytes = static_cast<volatile std::uint8_t*>(address);
    while (size-- != 0) *bytes++ = 0;
}

void capture_exception(Context* context) {
    if (context->env == nullptr || !context->env->ExceptionCheck()) return;
    jthrowable exception = context->env->ExceptionOccurred();
    context->env->ExceptionClear();
    if (context->original_exception == nullptr) context->original_exception = exception;
    else context->env->DeleteLocalRef(exception);
    context->status = FAILED;
}

bool publish_stats(Context* context) {
    if (context->env == nullptr || context->stats == nullptr) return true;
    context->env->SetLongArrayRegion(context->stats, 0, COUNTER_COUNT, context->counters);
    if (context->env->ExceptionCheck()) {
        capture_exception(context);
        return false;
    }
    return true;
}

bool may_continue(Context* context) {
    if (context->cancelled || context->original_exception != nullptr) return false;
    ++context->counters[GUARD_CHECKS];
    // Only functional diagnostics supply stats. The ordinary/performance path
    // has no live counter-array writes. A diagnostic guard may cancel based on
    // fixed row/write progress without accepting any pixels or model content.
    if (!publish_stats(context)) return false;
    if (context->env == nullptr) return true;
    const jboolean invalid = context->env->CallBooleanMethod(context->guard, context->guard_method);
    if (context->env->ExceptionCheck()) {
        capture_exception(context);
        return false;
    }
    if (invalid == JNI_TRUE) {
        context->cancelled = true;
        context->status = CANCELLED;
        return false;
    }
    return true;
}

png_voidp allocate_png(png_structp png, png_alloc_size_t size) {
    auto* context = static_cast<Context*>(png_get_mem_ptr(png));
    if (size > std::numeric_limits<std::size_t>::max() - sizeof(Allocation)) return nullptr;
    auto* allocation = static_cast<Allocation*>(std::calloc(1, sizeof(Allocation) + size));
    if (allocation == nullptr) return nullptr;
    allocation->bytes = size;
    if (context != nullptr) ++context->counters[ALLOCATIONS];
    return allocation + 1;
}

void free_png(png_structp png, png_voidp value) {
    if (value == nullptr) return;
    auto* context = static_cast<Context*>(png_get_mem_ptr(png));
    auto* allocation = static_cast<Allocation*>(value) - 1;
    const std::size_t bytes = allocation->bytes;
    erase(value, bytes);
    erase(allocation, sizeof(Allocation));
    std::free(allocation);
    if (context != nullptr) ++context->counters[FREES];
}

void png_failure(png_structp png, png_const_charp /* message */) {
    auto* context = static_cast<Context*>(png_get_error_ptr(png));
    if (context != nullptr && !context->cancelled) context->status = FAILED;
    // No JNI call or C++ stack unwinding is crossed. No encoder/library message
    // or source data is written to logcat or stderr.
    png_longjmp(png, 1);
}

void png_warning(png_structp /* png */, png_const_charp /* message */) {
    // Deliberately no payload-bearing library diagnostics.
}

void png_flush(png_structp /* png */) {}

void png_write(png_structp png, png_bytep data, png_size_t size) {
    auto* context = static_cast<Context*>(png_get_io_ptr(png));
    std::size_t consumed = 0;
    while (consumed < size) {
        const std::size_t remaining = size - consumed;
        const std::size_t count = remaining < SCRATCH_BYTES ? remaining : SCRATCH_BYTES;
        ++context->counters[WRITE_CALLS];
        if (!may_continue(context)) {
            if (context->cancelled) ++context->counters[REJECTED_WRITES];
            png_error(png, "FAST_PNG_STOPPED");
        }
        if (context->memory_output != nullptr) {
            if (count > context->memory_capacity - context->memory_written)
                png_error(png, "FAST_PNG_BOUNDED_OUTPUT");
            std::memcpy(context->memory_output + context->memory_written, data + consumed, count);
            context->memory_written += count;
        } else {
            context->env->SetByteArrayRegion(context->scratch, 0, static_cast<jsize>(count),
                reinterpret_cast<const jbyte*>(data + consumed));
            if (context->env->ExceptionCheck()) {
                capture_exception(context);
                png_error(png, "FAST_PNG_JNI_FAILED");
            }
            context->env->CallVoidMethod(context->output, context->write_method,
                context->scratch, 0, static_cast<jint>(count));
            if (context->env->ExceptionCheck()) {
                capture_exception(context);
                // Preserve the original Java throwable, including controlled
                // CapturePngCancelledIOException, until resources are retired.
                if (context->cancelled_class != nullptr && context->original_exception != nullptr &&
                    context->env->IsInstanceOf(context->original_exception, context->cancelled_class)) {
                    context->cancelled = true;
                    context->status = CANCELLED;
                    ++context->counters[REJECTED_WRITES];
                }
                png_error(png, "FAST_PNG_OUTPUT_FAILED");
            }
        }
        // Successful writes only. A destination that fails after partial I/O
        // cannot be inferred to have forwarded zero physical bytes.
        context->counters[FORWARDED_BYTES] += static_cast<jlong>(count);
        consumed += count;
    }
}

void destroy_codec(Context* context) {
    if (context->png != nullptr) {
        png_destroy_write_struct(&context->png, &context->info);
        ++context->counters[PNG_DESTROYED];
    }
}

// Common strided source path used by both Android Bitmap encoding and the
// bounded synthetic padded-stride self-test. The caller owns the source.
void encode_view(Context* context, const std::uint8_t* pixels,
                 std::uint32_t width, std::uint32_t height, std::size_t stride) {
    context->status = FAILED;
    if (pixels == nullptr || width == 0 || height == 0 ||
        width > PNG_UINT_31_MAX || height > PNG_UINT_31_MAX ||
        static_cast<std::uint64_t>(width) * 4 > stride ||
        static_cast<std::uint64_t>(height - 1) * stride + static_cast<std::uint64_t>(width) * 4 >
            std::numeric_limits<std::size_t>::max()) return;

    // Eligibility is established before any PNG output. Alpha flags alone do
    // not authorize a potentially transparent pixel or its unpremultiplication.
    for (std::uint32_t y = 0; y < height; ++y) {
        if (y % ROW_BLOCK == 0 && !may_continue(context)) return;
        const std::uint8_t* row = pixels + static_cast<std::size_t>(y) * stride;
        for (std::uint32_t x = 0; x < width; ++x) {
            if (row[static_cast<std::size_t>(x) * 4 + 3] != 255) {
                context->status = UNSUPPORTED;
                return;
            }
        }
        ++context->counters[ALPHA_ROWS_SCANNED];
    }
    if (!may_continue(context)) return;
    context->png = png_create_write_struct_2(PNG_LIBPNG_VER_STRING, context,
        png_failure, png_warning, context, allocate_png, free_png);
    if (context->png == nullptr) return;
    ++context->counters[PNG_CREATED];

    // All state modified after this point is in Context, not a non-volatile
    // automatic or a C++ object with a destructor. Every libpng failure returns
    // here before cleanup in the same JNI invocation.
    if (setjmp(png_jmpbuf(context->png)) != 0) {
        destroy_codec(context);
        return;
    }
    context->info = png_create_info_struct(context->png);
    if (context->info == nullptr) png_error(context->png, "FAST_PNG_ALLOCATION");
    png_set_write_fn(context->png, context, png_write, png_flush);
    // The complete scan above proves every source alpha is 255. RGB PNG
    // therefore preserves the same decoded RGBA samples without compressing
    // an unnecessary constant channel; the caller's Bitmap flags stay intact.
    png_set_IHDR(context->png, context->info, width, height, 8,
        PNG_COLOR_TYPE_RGB, PNG_INTERLACE_NONE, PNG_COMPRESSION_TYPE_BASE, PNG_FILTER_TYPE_BASE);
    if (!may_continue(context)) png_error(context->png, "FAST_PNG_STOPPED");
    // Pixel samples remain untouched. The metadata has to describe their
    // actual space; a Display P3 image must never be relabeled as sRGB.
    if (context->color_encoding == DISPLAY_P3) {
        png_set_iCCP(context->png, context->info, "Display P3", PNG_COMPRESSION_TYPE_BASE,
            mobileharness::png_color::kDisplayP3.data(),
            static_cast<png_uint_32>(mobileharness::png_color::kDisplayP3.size()));
    } else {
        png_set_sRGB_gAMA_and_cHRM(context->png, context->info, PNG_sRGB_INTENT_PERCEPTUAL);
    }
    if (!may_continue(context)) png_error(context->png, "FAST_PNG_STOPPED");
    png_set_filter(context->png, PNG_FILTER_TYPE_BASE, PNG_FILTER_NONE | PNG_FILTER_SUB | PNG_FILTER_UP);
    png_set_compression_level(context->png, 6);
    png_write_info(context->png, context->info);
    // libpng 1.6's write-side filler transform consumes four-channel RGBA
    // input and removes the trailing alpha in its private row buffer. Set it
    // after the RGB header, before the first row. png_write_row copies each
    // input row before transforming it, so padded source rows are read-only;
    // no whole-image RGB copy or additional application buffer is needed.
    png_set_filler(context->png, 0, PNG_FILLER_AFTER);
    for (std::uint32_t y = 0; y < height; ++y) {
        if (y % ROW_BLOCK == 0 && !may_continue(context)) png_error(context->png, "FAST_PNG_STOPPED");
        const std::uint8_t* row = pixels + static_cast<std::size_t>(y) * stride;
        png_write_row(context->png, row);
        ++context->counters[ROWS_WRITTEN];
    }
    if (!may_continue(context)) png_error(context->png, "FAST_PNG_STOPPED");
    png_write_end(context->png, context->info);
    if (!may_continue(context)) png_error(context->png, "FAST_PNG_STOPPED");
    context->status = ENCODED;
    destroy_codec(context);
}

void cleanup_jni(Context* context) {
    destroy_codec(context);
    if (context->pixels_locked) {
        const int result = AndroidBitmap_unlockPixels(context->env, context->bitmap);
        if (result == ANDROID_BITMAP_RESULT_SUCCESS) ++context->counters[UNLOCKS];
        else context->status = FAILED;
        context->locked_pixels = nullptr;
        context->pixels_locked = false;
        capture_exception(context);
    }
    if (context->scratch != nullptr) {
        // Scratch contains compressed source data. No whole-image native output
        // exists; erase this one bounded Java bridge buffer before releasing it.
        jbyte zero[SCRATCH_BYTES] = {};
        context->env->SetByteArrayRegion(context->scratch, 0, SCRATCH_BYTES, zero);
        capture_exception(context);
        context->env->DeleteLocalRef(context->scratch);
        context->scratch = nullptr;
    }
    publish_stats(context);
    if (context->cancelled_class != nullptr) context->env->DeleteLocalRef(context->cancelled_class);
}

} // namespace

extern "C" JNIEXPORT jint JNICALL
Java_org_mobileharness_app_platform_FastPngNative_encodeNative(
    JNIEnv* env, jclass /* type */, jobject bitmap, jobject output,
    jobject guard, jlongArray stats, jint color_encoding) {
    if (bitmap == nullptr || output == nullptr || guard == nullptr) return FAILED;
    if (color_encoding != SRGB && color_encoding != DISPLAY_P3) return UNSUPPORTED;
    if (stats != nullptr && env->GetArrayLength(stats) != COUNTER_COUNT) {
        jclass error = env->FindClass("java/lang/IllegalArgumentException");
        if (error != nullptr) env->ThrowNew(error, "FAST_PNG_STATS_SIZE");
        return FAILED;
    }
    auto* context = static_cast<Context*>(std::calloc(1, sizeof(Context)));
    if (context == nullptr) return FAILED;
    context->env = env; context->bitmap = bitmap; context->output = output;
    context->guard = guard; context->stats = stats; context->status = FAILED;
    context->color_encoding = color_encoding;
    jclass guard_class = env->GetObjectClass(guard);
    capture_exception(context);
    jclass output_class = context->original_exception == nullptr ? env->GetObjectClass(output) : nullptr;
    capture_exception(context);
    if (guard_class != nullptr && output_class != nullptr && context->original_exception == nullptr) {
        context->guard_method = env->GetMethodID(guard_class, "isInvalid", "()Z");
        capture_exception(context);
        if (context->original_exception == nullptr)
            context->write_method = env->GetMethodID(output_class, "write", "([BII)V");
        capture_exception(context);
        if (context->original_exception == nullptr)
            context->cancelled_class = env->FindClass("org/mobileharness/app/platform/CapturePngCancelledIOException");
    }
    capture_exception(context);
    if (guard_class != nullptr) env->DeleteLocalRef(guard_class);
    if (output_class != nullptr) env->DeleteLocalRef(output_class);
    if (context->original_exception == nullptr && context->guard_method != nullptr &&
        context->write_method != nullptr && may_continue(context)) {
        AndroidBitmapInfo info = {};
        const int info_result = AndroidBitmap_getInfo(env, bitmap, &info);
        capture_exception(context);
        if (context->original_exception == nullptr && info_result == ANDROID_BITMAP_RESULT_SUCCESS) {
            if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
                (info.flags & ANDROID_BITMAP_FLAGS_IS_HARDWARE) != 0) context->status = UNSUPPORTED;
            else {
                const int lock_result = AndroidBitmap_lockPixels(env, bitmap, &context->locked_pixels);
                if (lock_result == ANDROID_BITMAP_RESULT_SUCCESS) {
                    context->pixels_locked = true;
                    ++context->counters[LOCKS];
                }
                capture_exception(context);
                if (lock_result == ANDROID_BITMAP_RESULT_SUCCESS && context->locked_pixels != nullptr &&
                    context->original_exception == nullptr) {
                    context->scratch = env->NewByteArray(SCRATCH_BYTES);
                    capture_exception(context);
                    if (context->scratch != nullptr && context->original_exception == nullptr)
                        encode_view(context, static_cast<const std::uint8_t*>(context->locked_pixels),
                            info.width, info.height, info.stride);
                }
            }
        }
    }
    cleanup_jni(context);
    const jint result = context->status;
    jthrowable original = context->original_exception;
    erase(context, sizeof(Context));
    std::free(context);
    if (original != nullptr) {
        env->Throw(original);
        env->DeleteLocalRef(original);
    }
    return result;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_mobileharness_app_platform_FastPngNative_verifyPaddedStrideNative(
    JNIEnv* /* env */, jclass /* type */) {
    constexpr std::uint32_t WIDTH = 17;
    constexpr std::uint32_t HEIGHT = 19;
    constexpr std::size_t STRIDE = WIDTH * 4 + 13;
    std::uint8_t pixels[STRIDE * HEIGHT];
    std::uint8_t encoded[4096] = {};
    std::uint8_t decoded[WIDTH * HEIGHT * 4] = {};
    std::memset(pixels, 0xa5, sizeof(pixels));
    for (std::uint32_t y = 0; y < HEIGHT; ++y) {
        for (std::uint32_t x = 0; x < WIDTH; ++x) {
            std::uint8_t* pixel = pixels + y * STRIDE + x * 4;
            pixel[0] = static_cast<std::uint8_t>(x * 17 + y * 3);
            pixel[1] = static_cast<std::uint8_t>(x * 5 + y * 11);
            pixel[2] = static_cast<std::uint8_t>(x * 7 + y * 13);
            pixel[3] = 255;
        }
    }
    Context context = {};
    context.memory_output = encoded;
    context.memory_capacity = sizeof(encoded);
    encode_view(&context, pixels, WIDTH, HEIGHT, STRIDE);
    bool equal = context.status == ENCODED && context.memory_written >= 33 &&
        encoded[24] == 8 && encoded[25] == PNG_COLOR_TYPE_RGB &&
        context.counters[ROWS_WRITTEN] == HEIGHT &&
        context.counters[PNG_CREATED] == 1 && context.counters[PNG_DESTROYED] == 1 &&
        context.counters[ALLOCATIONS] == context.counters[FREES];
    png_image image = {};
    image.version = PNG_IMAGE_VERSION;
    if (equal && png_image_begin_read_from_memory(&image, encoded, context.memory_written) != 0) {
        image.format = PNG_FORMAT_RGBA;
        equal = image.width == WIDTH && image.height == HEIGHT &&
            png_image_finish_read(&image, nullptr, decoded, 0, nullptr) != 0;
        if (equal) {
            for (std::uint32_t y = 0; y < HEIGHT; ++y) {
                if (std::memcmp(pixels + y * STRIDE, decoded + y * WIDTH * 4, WIDTH * 4) != 0) {
                    equal = false;
                    break;
                }
            }
        }
    } else equal = false;
    png_image_free(&image);
    destroy_codec(&context);
    erase(pixels, sizeof(pixels)); erase(encoded, sizeof(encoded));
    erase(decoded, sizeof(decoded)); erase(&context, sizeof(context));
    return equal ? JNI_TRUE : JNI_FALSE;
}
