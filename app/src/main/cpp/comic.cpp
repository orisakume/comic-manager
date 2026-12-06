#include <archive.h>
#include <archive_entry.h>
#include <android/bitmap.h>
#include <jni.h>
#include <tiffio.h>
#include <algorithm>
#include <cctype>
#include <fstream>
#include <memory>
#include <new>
#include <string>
#include <vector>

using Archive = std::unique_ptr<archive, decltype(&archive_read_free)>;
using Tiff = std::unique_ptr<TIFF, decltype(&TIFFClose)>;

static std::string stringFrom(JNIEnv* env, jstring value) {
    const char* chars = env->GetStringUTFChars(value, nullptr);
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}

static void fail(JNIEnv* env, const char* message) {
    env->ThrowNew(env->FindClass("java/io/IOException"), message);
}

class Cancellation {
public:
    explicit Cancellation(JNIEnv* env) : env(env) {
        jclass type = env->FindClass("java/lang/Thread");
        auto current = env->GetStaticMethodID(type, "currentThread", "()Ljava/lang/Thread;");
        thread = env->CallStaticObjectMethod(type, current);
        interrupted = env->GetMethodID(type, "isInterrupted", "()Z");
    }

    bool check() {
        if (!env->CallBooleanMethod(thread, interrupted)) return false;
        fail(env, "Opening cancelled.");
        return true;
    }

private:
    JNIEnv* env;
    jobject thread;
    jmethodID interrupted;
};

static Archive openArchive(const std::string& path) {
    Archive reader(archive_read_new(), archive_read_free);
    archive_read_support_format_zip(reader.get());
    archive_read_support_format_rar(reader.get());
    archive_read_support_format_rar5(reader.get());
    archive_read_support_format_7zip(reader.get());
    archive_read_support_format_tar(reader.get());
    archive_read_support_filter_gzip(reader.get());
    archive_read_support_filter_xz(reader.get());
    if (archive_read_open_filename(reader.get(), path.c_str(), 10240) != ARCHIVE_OK) reader.reset();
    return reader;
}

static bool isImage(const std::string& name) {
    auto slash = name.find_last_of("/\\");
    auto leaf = name.substr(slash == std::string::npos ? 0 : slash + 1);
    if (leaf.empty() || leaf.front() == '.' || name.rfind("__MACOSX/", 0) == 0) return false;
    auto dot = leaf.find_last_of('.');
    if (dot == std::string::npos) return false;
    auto suffix = leaf.substr(dot + 1);
    for (char& ch : suffix) ch = static_cast<char>(std::tolower(static_cast<unsigned char>(ch)));
    return suffix == "jpeg" || suffix == "jpg" || suffix == "png" || suffix == "gif" ||
           suffix == "tif" || suffix == "tiff" || suffix == "bmp" || suffix == "webp" ||
           suffix == "avif" || suffix == "heif" || suffix == "heic";
}

static const char* entryName(archive_entry* entry) {
    const char* utf8 = archive_entry_pathname_utf8(entry);
    return utf8 ? utf8 : archive_entry_pathname(entry);
}

static bool naturalLess(const std::string& left, const std::string& right) {
    size_t a = 0, b = 0;
    while (a < left.size() && b < right.size()) {
        unsigned char x = left[a], y = right[b];
        if (std::isdigit(x) && std::isdigit(y)) {
            size_t ae = a, be = b;
            while (ae < left.size() && std::isdigit(static_cast<unsigned char>(left[ae]))) ++ae;
            while (be < right.size() && std::isdigit(static_cast<unsigned char>(right[be]))) ++be;
            while (a + 1 < ae && left[a] == '0') ++a;
            while (b + 1 < be && right[b] == '0') ++b;
            if (ae - a != be - b) return ae - a < be - b;
            int cmp = left.compare(a, ae - a, right, b, be - b);
            if (cmp != 0) return cmp < 0;
            a = ae;
            b = be;
        } else {
            if (std::tolower(x) != std::tolower(y)) return std::tolower(x) < std::tolower(y);
            ++a;
            ++b;
        }
    }
    if ((a == left.size()) != (b == right.size())) return a == left.size();
    return left < right;
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_panelshelf_reader_ComicSource_unpack(JNIEnv* env, jclass, jstring input, jstring output,
                                               jboolean coverOnly) {
    const auto path = stringFrom(env, input);
    const auto directory = stringFrom(env, output);
    Cancellation cancellation(env);
    if (cancellation.check()) return nullptr;
    auto reader = openArchive(path);
    if (!reader) {
        fail(env, "This archive could not be opened.");
        return nullptr;
    }
    archive_entry* entry;
    std::string first;
    int status;
    if (coverOnly) {
        while ((status = archive_read_next_header(reader.get(), &entry)) == ARCHIVE_OK ||
               status == ARCHIVE_WARN) {
            if (cancellation.check()) return nullptr;
            const char* name = entryName(entry);
            if (name && archive_entry_filetype(entry) == AE_IFREG && isImage(name) &&
                (first.empty() || naturalLess(name, first))) first = name;
        }
        if (first.empty() || status != ARCHIVE_EOF || !(reader = openArchive(path))) {
            fail(env, "No readable pages were found in this archive.");
            return nullptr;
        }
    }

    std::vector<std::string> names;
    uint64_t total = 0;
    while ((status = archive_read_next_header(reader.get(), &entry)) == ARCHIVE_OK ||
           status == ARCHIVE_WARN) {
        if (cancellation.check()) return nullptr;
        const char* name = entryName(entry);
        if (!name || archive_entry_filetype(entry) != AE_IFREG || !isImage(name) ||
            (coverOnly && name != first)) continue;
        const auto file = directory + "/" + std::to_string(names.size());
        std::ofstream data(file, std::ios::binary);
        char buffer[32768];
        la_ssize_t count;
        uint64_t pageBytes = 0;
        while ((count = archive_read_data(reader.get(), buffer, sizeof(buffer))) > 0) {
            if (cancellation.check()) return nullptr;
            pageBytes += count;
            total += count;
            if (pageBytes > 256ULL * 1024 * 1024 || total > 4ULL * 1024 * 1024 * 1024) {
                fail(env, "The extracted pages exceed the local cache limit.");
                return nullptr;
            }
            data.write(buffer, count);
        }
        data.close();
        if (count < 0 || !data) {
            fail(env, "Could not extract a comic page. The archive may be damaged or encrypted.");
            return nullptr;
        }
        names.emplace_back(name);
        if (coverOnly) break;
        if (names.size() == 20000) {
            fail(env, "This archive has too many pages.");
            return nullptr;
        }
    }
    if (names.empty() || (!coverOnly && status != ARCHIVE_EOF)) {
        fail(env, "No readable pages were found in this archive.");
        return nullptr;
    }
    jclass stringClass = env->FindClass("java/lang/String");
    auto result = env->NewObjectArray(static_cast<jsize>(names.size()), stringClass, nullptr);
    jmethodID constructor = env->GetMethodID(stringClass, "<init>", "([BLjava/lang/String;)V");
    jstring encoding = env->NewStringUTF("UTF-8");
    for (size_t i = 0; i < names.size(); ++i) {
        jsize length = static_cast<jsize>(names[i].size());
        auto bytes = env->NewByteArray(length);
        env->SetByteArrayRegion(bytes, 0, length, reinterpret_cast<const jbyte*>(names[i].data()));
        auto name = env->NewObject(stringClass, constructor, bytes, encoding);
        env->SetObjectArrayElement(result, static_cast<jsize>(i), name);
        env->DeleteLocalRef(bytes);
        env->DeleteLocalRef(name);
    }
    return result;
}

static bool tiffSize(TIFF* file, uint32_t& width, uint32_t& height) {
    return file && TIFFGetField(file, TIFFTAG_IMAGEWIDTH, &width) &&
           TIFFGetField(file, TIFFTAG_IMAGELENGTH, &height) && width && height;
}

static Tiff openTiff(const std::string& path) {
    using Options = std::unique_ptr<TIFFOpenOptions, decltype(&TIFFOpenOptionsFree)>;
    Options options(TIFFOpenOptionsAlloc(), TIFFOpenOptionsFree);
    if (!options) return Tiff(nullptr, TIFFClose);
    TIFFOpenOptionsSetMaxSingleMemAlloc(options.get(), 128 * 1024 * 1024);
    TIFFOpenOptionsSetMaxCumulatedMemAlloc(options.get(), 160 * 1024 * 1024);
    return Tiff(TIFFOpenExt(path.c_str(), "r", options.get()), TIFFClose);
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_panelshelf_reader_ComicSource_tiffSize(JNIEnv* env, jclass, jstring path, jint index) {
    auto file = openTiff(stringFrom(env, path));
    uint32_t width, height;
    if (!file || !TIFFSetDirectory(file.get(), index) || !tiffSize(file.get(), width, height)) return 0;
    return (static_cast<jlong>(width) << 32) | height;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_panelshelf_reader_ComicSource_tiffPages(JNIEnv* env, jclass, jstring path) {
    auto file = openTiff(stringFrom(env, path));
    return file ? TIFFNumberOfDirectories(file.get()) : 0;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_panelshelf_reader_ComicSource_renderTiff(JNIEnv* env, jclass, jstring path, jint index,
                                                    jobject bitmap) {
    auto file = openTiff(stringFrom(env, path));
    uint32_t width, height;
    AndroidBitmapInfo info;
    if (!file || !TIFFSetDirectory(file.get(), index) || !tiffSize(file.get(), width, height) ||
        AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
        info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || static_cast<uint64_t>(width) * height > 40000000) {
        return false;
    }
    std::unique_ptr<uint32_t[]> raster(new (std::nothrow) uint32_t[static_cast<size_t>(width) * height]);
    if (!raster || !TIFFReadRGBAImageOriented(file.get(), width, height, raster.get(), ORIENTATION_TOPLEFT, 1)) {
        return false;
    }
    void* pixels;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS) return false;
    for (uint32_t y = 0; y < info.height; ++y) {
        auto row = reinterpret_cast<uint32_t*>(static_cast<char*>(pixels) + y * info.stride);
        const auto* source = raster.get() + static_cast<uint64_t>(y) * height / info.height * width;
        for (uint32_t x = 0; x < info.width; ++x) row[x] = source[static_cast<uint64_t>(x) * width / info.width];
    }
    AndroidBitmap_unlockPixels(env, bitmap);
    return true;
}
