#include <jni.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

#include <android/log.h>
#include <sys/system_properties.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cerrno>
#include <cstddef>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <memory>
#include <new>
#include <stdexcept>
#include <string>
#include <thread>
#include <vector>

namespace {

struct VipsImage;
struct VipsSource;

// C ABI values from libvips v8.18.6 public headers; no libvips C++ dependency.
enum VipsBandFormat { VIPS_FORMAT_UCHAR = 0 };
enum VipsInterpretation { VIPS_INTERPRETATION_sRGB = 22 };
enum VipsSize { VIPS_SIZE_DOWN = 2 };
enum VipsAccess { VIPS_ACCESS_RANDOM = 0 };

struct PendingJavaException {};

struct Api {
    void* handle;
    VipsSource* (*sourceNew)(int);
    VipsImage* (*imageNew)(VipsSource*, const char*, ...);
    VipsImage* (*imageNewFromMemory)(const void*, std::size_t, int, int, int, VipsBandFormat);
    int (*width)(const VipsImage*);
    int (*height)(const VipsImage*);
    int (*bands)(const VipsImage*);
    VipsBandFormat (*format)(const VipsImage*);
    std::size_t (*typeOf)(const VipsImage*, const char*);
    int (*getInt)(const VipsImage*, const char*, int*);
    int (*remove)(VipsImage*, const char*);
    int (*hasAlpha)(VipsImage*);
    int (*autorot)(VipsImage*, VipsImage**, ...);
    int (*thumbnail)(VipsImage*, VipsImage**, int, ...);
    int (*colourspace)(VipsImage*, VipsImage**, VipsInterpretation, ...);
    int (*cast)(VipsImage*, VipsImage**, VipsBandFormat, ...);
    int (*bandjoinConst)(VipsImage*, VipsImage**, double*, int, ...);
    int (*premultiply)(VipsImage*, VipsImage**, ...);
    int (*unpremultiply)(VipsImage*, VipsImage**, ...);
    void* (*writeMemory)(VipsImage*, std::size_t*);
    const char* (*errorBuffer)();
    void (*errorClear)();
    void (*unref)(void*);
    void (*freeMemory)(void*);

    template<typename T>
    void load(T& destination, const char* name) {
        destination = reinterpret_cast<T>(dlsym(handle, name));
        if (!destination) {
            throw std::runtime_error(std::string("Missing imagedecoder symbol: ") + name);
        }
    }

    Api() : handle(dlopen("libimagedecoder2.so", RTLD_NOW | RTLD_LOCAL)) {
        if (!handle) {
            const char* error = dlerror();
            throw std::runtime_error(error ? error : "Cannot load imagedecoder2");
        }
        // Java loads imagedecoder2 first for JNI_OnLoad; keep its handle resident.
        load(sourceNew, "vips_source_new_from_descriptor");
        load(imageNew, "vips_image_new_from_source");
        load(imageNewFromMemory, "vips_image_new_from_memory");
        load(width, "vips_image_get_width");
        load(height, "vips_image_get_height");
        load(bands, "vips_image_get_bands");
        load(format, "vips_image_get_format");
        load(typeOf, "vips_image_get_typeof");
        load(getInt, "vips_image_get_int");
        load(remove, "vips_image_remove");
        load(hasAlpha, "vips_image_hasalpha");
        load(autorot, "vips_autorot");
        load(thumbnail, "vips_thumbnail_image");
        load(colourspace, "vips_colourspace");
        load(cast, "vips_cast");
        load(bandjoinConst, "vips_bandjoin_const");
        load(premultiply, "vips_premultiply");
        load(unpremultiply, "vips_unpremultiply");
        load(writeMemory, "vips_image_write_to_memory");
        load(errorBuffer, "vips_error_buffer");
        load(errorClear, "vips_error_clear");
        load(unref, "g_object_unref");
        load(freeMemory, "g_free");
    }
};

Api& api() {
    static Api instance;
    return instance;
}

void checkJava(JNIEnv* env) {
    if (env->ExceptionCheck()) {
        throw PendingJavaException{};
    }
}

void require(bool condition, const char* message) {
    if (!condition) {
        throw std::runtime_error(message);
    }
}

void checkVips(Api& a, int status) {
    if (status != 0) {
        const char* error = a.errorBuffer();
        std::string message = error && *error ? error : "Image decoding failed";
        a.errorClear();
        throw std::runtime_error(message);
    }
}

void throwJava(JNIEnv* env, const char* type, const char* message) noexcept {
    if (!env->ExceptionCheck()) {
        jclass exception = env->FindClass(type);
        if (exception) {
            env->ThrowNew(exception, message);
            env->DeleteLocalRef(exception);
        }
    }
}

template<typename T>
struct Object {
    Api& a;
    T* value = nullptr;
    explicit Object(Api& api) : a(api) {}
    ~Object() { if (value) a.unref(value); }
    Object(const Object&) = delete;
    Object& operator=(const Object&) = delete;
};

struct Descriptor {
    int value = -1;
    ~Descriptor() { if (value >= 0) close(value); }
    Descriptor() = default;
    Descriptor(const Descriptor&) = delete;
    Descriptor& operator=(const Descriptor&) = delete;
};

std::string filePath(JNIEnv* env, jstring path) {
    require(path != nullptr, "Image path is null");
    const jsize length = env->GetStringLength(path);
    checkJava(env);
    const jchar* chars = env->GetStringChars(path, nullptr);
    checkJava(env);
    if (!chars) throw std::bad_alloc();
    struct Release {
        JNIEnv* env;
        jstring string;
        const jchar* chars;
        ~Release() { env->ReleaseStringChars(string, chars); }
    } release{env, path, chars};
    std::string result;
    for (jsize i = 0; i < length; ++i) {
        uint32_t c = chars[i];
        require(c != 0, "Image path contains NUL");
        if (c >= 0xd800 && c <= 0xdbff) {
            require(i + 1 < length && chars[i + 1] >= 0xdc00 && chars[i + 1] <= 0xdfff,
                    "Invalid UTF-16 image path");
            c = 0x10000 + ((c - 0xd800) << 10) + (chars[++i] - 0xdc00);
        } else {
            require(c < 0xdc00 || c > 0xdfff, "Invalid UTF-16 image path");
        }
        if (c < 0x80) {
            result.push_back(static_cast<char>(c));
        } else {
            if (c < 0x800) {
                result.push_back(static_cast<char>(0xc0 | (c >> 6)));
            } else {
                if (c < 0x10000) {
                    result.push_back(static_cast<char>(0xe0 | (c >> 12)));
                } else {
                    result.push_back(static_cast<char>(0xf0 | (c >> 18)));
                    result.push_back(static_cast<char>(0x80 | ((c >> 12) & 0x3f)));
                }
                result.push_back(static_cast<char>(0x80 | ((c >> 6) & 0x3f)));
            }
            result.push_back(static_cast<char>(0x80 | (c & 0x3f)));
        }
    }
    return result;
}

void validateSourceSize(Api& a, VipsImage* image) {
    const int w = a.width(image);
    const int h = a.height(image);
    require(w > 0 && h > 0 && uint64_t(w) * uint64_t(h) <= (uint64_t(1) << 28),
            "Image exceeds source pixel limit");
}

struct Input {
    Descriptor fd;
    Object<VipsSource> source;
    Object<VipsImage> header;
    Object<VipsImage> oriented;

    Input(Api& a, const std::string& path) : source(a), header(a), oriented(a) {
        fd.value = open(path.c_str(), O_RDONLY | O_CLOEXEC | O_NONBLOCK);
        if (fd.value < 0) throw std::runtime_error(std::strerror(errno));
        struct stat statBuffer{};
        if (fstat(fd.value, &statBuffer) != 0) throw std::runtime_error(std::strerror(errno));
        require(S_ISREG(statBuffer.st_mode) && statBuffer.st_size > 0 &&
                    uint64_t(statBuffer.st_size) <= (uint64_t(512) << 20),
                "Image must be a regular file no larger than 512 MiB");
        a.errorClear();
        source.value = a.sourceNew(fd.value);
        checkVips(a, source.value ? 0 : -1);
        header.value = a.imageNew(source.value, "", "access", VIPS_ACCESS_RANDOM, nullptr);
        checkVips(a, header.value ? 0 : -1);
        validateSourceSize(a, header.value);
        checkVips(a, a.autorot(header.value, &oriented.value, nullptr));
        validateSourceSize(a, oriented.value);
    }
};

uint64_t outputBytes(Api& a, VipsImage* image, uint64_t budget) {
    const int w = a.width(image);
    const int h = a.height(image);
    require(w > 0 && h > 0 && w <= 16384 && h <= 16384,
            "Invalid output dimensions");
    const uint64_t bytes = uint64_t(w) * uint64_t(h) * 4;
    require(bytes <= budget, "Decoded image exceeds byte budget");
    return bytes;
}

jobject copyBitmap(JNIEnv* env, void* pixels, uint64_t bytes, int w, int h, bool alpha) {
    jclass bitmapClass = env->FindClass("android/graphics/Bitmap");
    checkJava(env);
    jclass configClass = env->FindClass("android/graphics/Bitmap$Config");
    checkJava(env);
    jfieldID configField = env->GetStaticFieldID(configClass, "ARGB_8888",
                                               "Landroid/graphics/Bitmap$Config;");
    checkJava(env);
    jobject config = env->GetStaticObjectField(configClass, configField);
    checkJava(env);
    jmethodID create = env->GetStaticMethodID(bitmapClass, "createBitmap",
            "(IILandroid/graphics/Bitmap$Config;)Landroid/graphics/Bitmap;");
    checkJava(env);
    jmethodID copy = env->GetMethodID(bitmapClass, "copyPixelsFromBuffer", "(Ljava/nio/Buffer;)V");
    checkJava(env);
    jmethodID setAlpha = env->GetMethodID(bitmapClass, "setHasAlpha", "(Z)V");
    checkJava(env);
    jmethodID setPremultiplied = env->GetMethodID(bitmapClass, "setPremultiplied", "(Z)V");
    checkJava(env);
    jobject buffer = env->NewDirectByteBuffer(pixels, static_cast<jlong>(bytes));
    checkJava(env);
    if (!buffer) throw std::bad_alloc();
    jobject bitmap = env->CallStaticObjectMethod(bitmapClass, create, w, h, config);
    checkJava(env);
    if (!bitmap) throw std::bad_alloc();
    env->CallVoidMethod(bitmap, copy, buffer);
    checkJava(env);
    env->CallVoidMethod(bitmap, setAlpha, alpha ? JNI_TRUE : JNI_FALSE);
    checkJava(env);
    if (alpha) {
        env->CallVoidMethod(bitmap, setPremultiplied, JNI_TRUE);
        checkJava(env);
    }
    return bitmap;
}

// -------------------------------------------------------- libheif direct
//
// libvips never touches the decoder thread count and libheif's default is a
// single thread, so a 18 MP AVIF page costs ~4 s here. The imagedecoder
// library exports the whole libheif API, so AVIF is decoded directly with as
// many threads as the device has and libvips is left with the cheap part:
// filter the finished pixels down to what the panel can show.

struct HeifError {
    int code;
    int subcode;
    const char* message;
};

using HeifContext = void;
using HeifImageHandle = void;
using HeifImage = void;

enum {
    kHeifColorspaceRgb = 1,
    kHeifChromaInterleavedRgb = 10,
    kHeifChromaInterleavedRgba = 11,
    kHeifChannelInterleaved = 10
};

struct HeifApi {
    void* handle = nullptr;
    HeifContext* (*contextAlloc)() = nullptr;
    void (*contextFree)(HeifContext*) = nullptr;
    HeifError (*readFile)(HeifContext*, const char*, const void*) = nullptr;
    void (*setThreads)(HeifContext*, int) = nullptr;
    HeifError (*primaryHandle)(const HeifContext*, HeifImageHandle**) = nullptr;
    void (*handleRelease)(const HeifImageHandle*) = nullptr;
    int (*handleWidth)(const HeifImageHandle*) = nullptr;
    int (*handleHeight)(const HeifImageHandle*) = nullptr;
    int (*handleAlpha)(const HeifImageHandle*) = nullptr;
    HeifError (*decodeImage)(const HeifImageHandle*, HeifImage**, int, int, const void*) = nullptr;
    // Both take the channel to describe; the interleaved plane has its own.
    int (*imageWidth)(const HeifImage*, int) = nullptr;
    int (*imageHeight)(const HeifImage*, int) = nullptr;
    const uint8_t* (*plane)(const HeifImage*, int, int*) = nullptr;
    void (*imageRelease)(HeifImage*) = nullptr;
    bool ready = false;

    template<typename T>
    bool grab(T& function, const char* name) {
        function = reinterpret_cast<T>(dlsym(handle, name));
        return function != nullptr;
    }

    HeifApi() {
        handle = dlopen("libimagedecoder2.so", RTLD_NOW | RTLD_LOCAL);
        if (!handle) {
            return;
        }
        if (!grab(contextAlloc, "heif_context_alloc")
            || !grab(contextFree, "heif_context_free")
            || !grab(readFile, "heif_context_read_from_file")
            || !grab(setThreads, "heif_context_set_max_decoding_threads")
            || !grab(primaryHandle, "heif_context_get_primary_image_handle")
            || !grab(handleRelease, "heif_image_handle_release")
            || !grab(handleWidth, "heif_image_handle_get_width")
            || !grab(handleHeight, "heif_image_handle_get_height")
            || !grab(handleAlpha, "heif_image_handle_has_alpha_channel")
            || !grab(decodeImage, "heif_decode_image")
            || !grab(imageWidth, "heif_image_get_width")
            || !grab(imageHeight, "heif_image_get_height")
            || !grab(plane, "heif_image_get_plane_readonly")
            || !grab(imageRelease, "heif_image_release")) {
            __android_log_print(ANDROID_LOG_WARN, "MangaImageDecoder",
                                "libheif symbols missing, keeping libvips");
            return;
        }
        ready = true;
    }
};

HeifApi& heifApi() {
    static HeifApi instance;
    return instance;
}

struct HeifContextRef {
    HeifContext* value = nullptr;
    ~HeifContextRef() { if (value) heifApi().contextFree(value); }
};

struct HeifHandleRef {
    HeifImageHandle* value = nullptr;
    ~HeifHandleRef() { if (value) heifApi().handleRelease(value); }
};

struct HeifImageRef {
    HeifImage* value = nullptr;
    ~HeifImageRef() { if (value) heifApi().imageRelease(value); }
};

int heifThreads() {
    static const int threads = [] {
        char value[PROP_VALUE_MAX] = {0};
        int count = __system_property_get("debug.manga.heif_threads", value) > 0
                ? std::atoi(value) : 0;
        if (count <= 0) {
            count = static_cast<int>(std::thread::hardware_concurrency());
        }
        return std::max(1, std::min(8, count));
    }();
    return threads;
}

bool heifDirectEnabled() {
    static const bool enabled = [] {
        char value[PROP_VALUE_MAX] = {0};
        return __system_property_get("debug.manga.heif_direct", value) <= 0
                || value[0] != '0';
    }();
    return enabled;
}

jobject decodeHeifDirect(JNIEnv* env, jstring path, jint sample, jlong byteBudget,
                         jintArray sourceSize) {
    require(sample >= 1 && byteBudget >= 4, "Invalid sample or byte budget");
    require(sourceSize != nullptr, "sourceSize is null");
    require(env->GetArrayLength(sourceSize) >= 2, "sourceSize must contain at least two elements");
    checkJava(env);

    HeifApi& h = heifApi();
    Api& a = api();

    HeifContextRef context;
    context.value = h.contextAlloc();
    require(context.value != nullptr, "heif: cannot allocate a context");

    const std::string file = filePath(env, path);
    HeifError error = h.readFile(context.value, file.c_str(), nullptr);
    if (error.code) {
        throw std::runtime_error(error.message && *error.message
                ? error.message : "heif: cannot read file");
    }
    h.setThreads(context.value, heifThreads());

    HeifHandleRef handle;
    error = h.primaryHandle(context.value, &handle.value);
    require(!error.code && handle.value != nullptr, "heif: no primary image");

    const int sourceW = h.handleWidth(handle.value);
    const int sourceH = h.handleHeight(handle.value);
    require(sourceW > 0 && sourceH > 0
                && uint64_t(sourceW) * uint64_t(sourceH) <= (uint64_t(1) << 28),
            "Image exceeds source pixel limit");
    const jint dimensions[] = {sourceW, sourceH};
    env->SetIntArrayRegion(sourceSize, 0, 2, dimensions);
    checkJava(env);

    // Alpha pages keep using libvips: they need premultiplication and are rare
    // enough that a second code path for them is not worth it.
    if (h.handleAlpha(handle.value) != 0) {
        return nullptr;
    }

    // libheif only builds an interleaved plane for the chroma it was asked
    // for, and RGBA is the one it always supports; RGB is tried second.
    HeifImageRef image;
    const uint8_t* pixels = nullptr;
    int channels = 0;
    int width = 0;
    int height = 0;
    int stride = 0;
    for (int attempt = 0; attempt < 2 && pixels == nullptr; attempt++) {
        const int chroma = attempt == 0 ? kHeifChromaInterleavedRgba : kHeifChromaInterleavedRgb;
        const int bands = attempt == 0 ? 4 : 3;
        error = h.decodeImage(handle.value, &image.value, kHeifColorspaceRgb, chroma, nullptr);
        if (error.code || image.value == nullptr) {
            image.value = nullptr;
            continue;
        }
        width = h.imageWidth(image.value, kHeifChannelInterleaved);
        height = h.imageHeight(image.value, kHeifChannelInterleaved);
        stride = 0;
        const uint8_t* plane = h.plane(image.value, kHeifChannelInterleaved, &stride);
        if (width > 0 && height > 0 && plane != nullptr && stride >= width * bands) {
            pixels = plane;
            channels = bands;
            break;
        }
        // Say what the decoder actually produced, so a version bump that
        // changes the layout does not fail silently.
        for (int channel = 0; channel <= 10; channel++) {
            int probe = 0;
            const uint8_t* data = h.plane(image.value, channel, &probe);
            if (data != nullptr) {
                __android_log_print(ANDROID_LOG_WARN, "MangaImageDecoder",
                                    "heif channel %d stride %d (wanted chroma %d)",
                                    channel, probe, chroma);
            }
        }
        h.imageRelease(image.value);
        image.value = nullptr;
    }
    require(pixels != nullptr, "heif: no interleaved plane");

    // libheif is free to pad rows; libvips wants the bands packed.
    std::vector<uint8_t> packed;
    const void* source = pixels;
    const std::size_t rowBytes = static_cast<std::size_t>(width) * channels;
    if (stride != static_cast<int>(rowBytes)) {
        packed.resize(rowBytes * static_cast<std::size_t>(height));
        for (int y = 0; y < height; y++) {
            std::memcpy(packed.data() + static_cast<std::size_t>(y) * rowBytes,
                        pixels + static_cast<std::size_t>(y) * stride, rowBytes);
        }
        source = packed.data();
    }

    const uint64_t budget = static_cast<uint64_t>(byteBudget);
    uint64_t scale = 1;
    while (scale < static_cast<uint64_t>(sample)) {
        scale *= 2;
    }
    uint64_t targetW = 0;
    uint64_t targetH = 0;
    do {
        targetW = std::max(uint64_t(1), uint64_t(width) / scale);
        targetH = std::max(uint64_t(1), uint64_t(height) / scale);
        if (targetW <= 16384 && targetH <= 16384 && targetW * targetH * 4 <= budget) {
            break;
        }
        scale *= 2;
    } while (true);

    Object<VipsImage> memory(a);
    memory.value = a.imageNewFromMemory(source, rowBytes * static_cast<std::size_t>(height),
                                        width, height, channels, VIPS_FORMAT_UCHAR);
    checkVips(a, memory.value ? 0 : -1);

    // No colourspace() here: libheif already applied the NCLX matrix, and the
    // memory image has no interpretation to convert from.
    Object<VipsImage> thumbnail(a), bytesImage(a), rgba(a);
    checkVips(a, a.thumbnail(memory.value, &thumbnail.value, static_cast<int>(targetW),
                             "height", static_cast<int>(targetH),
                             "size", VIPS_SIZE_DOWN, "no_rotate", 1, nullptr));
    checkVips(a, a.cast(thumbnail.value, &bytesImage.value, VIPS_FORMAT_UCHAR, nullptr));
    // handleAlpha() was false, so an RGBA plane carries 255 everywhere and the
    // page stays opaque either way.
    VipsImage* rgbaImage = bytesImage.value;
    if (channels == 3) {
        double opaque = 255.0;
        checkVips(a, a.bandjoinConst(bytesImage.value, &rgba.value, &opaque, 1, nullptr));
        rgbaImage = rgba.value;
    }
    require(a.bands(rgbaImage) == 4, "Unexpected sRGB channel count");

    const uint64_t expectedBytes = outputBytes(a, rgbaImage, budget);
    std::size_t size = 0;
    errno = 0;
    std::unique_ptr<void, void (*)(void*)> rendered(a.writeMemory(rgbaImage, &size), a.freeMemory);
    if (!rendered) {
        if (errno == ENOMEM) {
            throw std::bad_alloc();
        }
        checkVips(a, -1);
    }
    require(size == expectedBytes && size <= budget, "Unexpected rendered byte count");
    return copyBitmap(env, rendered.get(), size, a.width(rgbaImage), a.height(rgbaImage), false);
}

jobject tryDecodeHeifDirect(JNIEnv* env, jstring path, jint sample, jlong byteBudget,
                            jintArray sourceSize) noexcept {
    if (!heifDirectEnabled() || !heifApi().ready) {
        return nullptr;
    }
    const auto started = std::chrono::steady_clock::now();
    try {
        jobject bitmap = decodeHeifDirect(env, path, sample, byteBudget, sourceSize);
        if (bitmap) {
            const long long elapsed = std::chrono::duration_cast<std::chrono::milliseconds>(
                    std::chrono::steady_clock::now() - started).count();
            __android_log_print(ANDROID_LOG_INFO, "MangaImageDecoder",
                                "heif direct %d threads %lld ms", heifThreads(), elapsed);
        }
        return bitmap;
    } catch (const PendingJavaException&) {
        return nullptr;
    } catch (const std::exception& error) {
        __android_log_print(ANDROID_LOG_WARN, "MangaImageDecoder",
                            "heif direct unavailable: %s", error.what());
        return nullptr;
    } catch (...) {
        return nullptr;
    }
}

jobject decode(JNIEnv* env, jstring path, jint sample, jlong byteBudget, jintArray sourceSize) {
    require(sample >= 1 && byteBudget >= 4, "Invalid sample or byte budget");
    require(sourceSize != nullptr, "sourceSize is null");
    const jsize length = env->GetArrayLength(sourceSize);
    checkJava(env);
    require(length >= 2, "sourceSize must contain at least two elements");
    Api& a = api();
    Input input(a, filePath(env, path));
    VipsImage* image = input.oriented.value;
    const jint dimensions[] = {a.width(image), a.height(image)};
    env->SetIntArrayRegion(sourceSize, 0, 2, dimensions);
    checkJava(env);
    const uint64_t budget = static_cast<uint64_t>(byteBudget);
    uint64_t scale = 1;
    while (scale < static_cast<uint64_t>(sample)) scale *= 2;
    uint64_t targetW, targetH;
    do {
        targetW = std::max(uint64_t(1), uint64_t(dimensions[0]) / scale);
        targetH = std::max(uint64_t(1), uint64_t(dimensions[1]) / scale);
        if (targetW <= 16384 && targetH <= 16384 && targetW * targetH * 4 <= budget) break;
        scale *= 2;
    } while (true);

    const bool alpha = a.hasAlpha(image) != 0;
    Object<VipsImage> straight(a), restored(a), thumbnail(a), rgb(a), bytesImage(a);
    Object<VipsImage> rgba(a), premultiplied(a), finalImage(a);
    int alreadyPremultiplied = 0;
    if (a.typeOf(image, "premultiplied")) {
        checkVips(a, a.getInt(image, "premultiplied", &alreadyPremultiplied));
    }
    if (alreadyPremultiplied) {
        require(alpha, "Premultiplied image has no alpha channel");
        const VipsBandFormat originalFormat = a.format(image);
        checkVips(a, a.unpremultiply(image, &straight.value, nullptr));
        checkVips(a, a.cast(straight.value, &restored.value, originalFormat, nullptr));
        a.remove(restored.value, "premultiplied");
        image = restored.value;
    }
    checkVips(a, a.thumbnail(image, &thumbnail.value, static_cast<int>(targetW),
            "height", static_cast<int>(targetH), "size", VIPS_SIZE_DOWN,
            "no_rotate", 1, "export_profile", "srgb", nullptr));
    checkVips(a, a.colourspace(thumbnail.value, &rgb.value, VIPS_INTERPRETATION_sRGB, nullptr));
    checkVips(a, a.cast(rgb.value, &bytesImage.value, VIPS_FORMAT_UCHAR, nullptr));
    image = bytesImage.value;
    require(a.bands(image) == (alpha ? 4 : 3), "Unexpected sRGB channel count");
    if (!alpha) {
        double opaque = 255.0;
        checkVips(a, a.bandjoinConst(image, &rgba.value, &opaque, 1, nullptr));
        image = rgba.value;
    } else {
        // Bitmap consumes premultiplied RGBA bytes, not merely a premultiplied flag.
        checkVips(a, a.premultiply(image, &premultiplied.value, "max_alpha", 255.0, nullptr));
        checkVips(a, a.cast(premultiplied.value, &finalImage.value, VIPS_FORMAT_UCHAR, nullptr));
        image = finalImage.value;
    }
    require(a.bands(image) == 4 && a.format(image) == VIPS_FORMAT_UCHAR,
            "Output is not RGBA8");
    const uint64_t expectedBytes = outputBytes(a, image, budget);
    std::size_t size = 0;
    errno = 0;
    std::unique_ptr<void, void (*)(void*)> pixels(a.writeMemory(image, &size), a.freeMemory);
    if (!pixels) {
        if (errno == ENOMEM) throw std::bad_alloc();
        checkVips(a, -1);
    }
    require(size == expectedBytes && size <= budget, "Unexpected rendered byte count");
    return copyBitmap(env, pixels.get(), size, a.width(image), a.height(image), alpha);
}

} // namespace

extern "C" JNIEXPORT jintArray JNICALL
Java_com_igalia_wolvic_manga_MangaImageDecoder_nativeReadBounds(JNIEnv* env, jclass, jstring path) {
    try {
        Api& a = api();
        Input input(a, filePath(env, path));
        const jint dimensions[] = {a.width(input.oriented.value), a.height(input.oriented.value)};
        jintArray result = env->NewIntArray(2);
        checkJava(env);
        if (!result) throw std::bad_alloc();
        env->SetIntArrayRegion(result, 0, 2, dimensions);
        checkJava(env);
        return result;
    } catch (const PendingJavaException&) {
    } catch (const std::bad_alloc&) {
        throwJava(env, "java/lang/OutOfMemoryError", "Cannot allocate image bounds");
    } catch (const std::exception& error) {
        throwJava(env, "java/io/IOException", error.what());
    } catch (...) {
        throwJava(env, "java/io/IOException", "Cannot read image bounds");
    }
    return nullptr;
}

extern "C" JNIEXPORT jobject JNICALL
Java_com_igalia_wolvic_manga_MangaImageDecoder_nativeDecodeSdr(
        JNIEnv* env, jclass, jstring path, jint sample, jlong byteBudget, jintArray sourceSize) {
    try {
        if (jobject direct = tryDecodeHeifDirect(env, path, sample, byteBudget, sourceSize)) {
            return direct;
        }
        return decode(env, path, sample, byteBudget, sourceSize);
    } catch (const PendingJavaException&) {
    } catch (const std::bad_alloc&) {
        throwJava(env, "java/lang/OutOfMemoryError", "Cannot allocate decoded image");
    } catch (const std::exception& error) {
        throwJava(env, "java/io/IOException", error.what());
    } catch (...) {
        throwJava(env, "java/io/IOException", "Cannot decode image");
    }
    return nullptr;
}
