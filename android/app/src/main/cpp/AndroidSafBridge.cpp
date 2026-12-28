#include "xrCore/Android/AndroidLooseAssets.hpp"
#include <fstream>
#include <mutex>
#include "AndroidSafBridge.hpp"

#include <SDL_system.h>
#include <SDL_timer.h>

#include <android/log.h>
#include <jni.h>

#include <cstdlib>

namespace
{
thread_local JNIEnv* preparationEnv = nullptr;
thread_local jobject preparationTarget = nullptr;
constexpr const char* LogTag = "OpenXRay";

bool ClearPendingException(JNIEnv* environment, const char* operation)
{
    if (!environment->ExceptionCheck())
        return false;

    environment->ExceptionDescribe();
    environment->ExceptionClear();
    __android_log_print(ANDROID_LOG_ERROR, LogTag, "SAF JNI exception during %s", operation);
    return true;
}

bool GetActivity(JNIEnv*& environment, jobject& activity, jclass& activityClass)
{
    if (preparationEnv)
    {
        environment = preparationEnv;
        activity = environment->NewLocalRef(preparationTarget);
    }
    else
    {
        environment = static_cast<JNIEnv*>(SDL_AndroidGetJNIEnv());
        activity = reinterpret_cast<jobject>(SDL_AndroidGetActivity());
    }
    if (!environment || !activity)
        return false;

    activityClass = environment->GetObjectClass(activity);
    if (!activityClass || ClearPendingException(environment, "activity lookup"))
    {
        environment->DeleteLocalRef(activity);
        activity = nullptr;
        return false;
    }
    return true;
}
} // namespace

bool AndroidSafListDirectory(const char* relativePath, std::vector<AndroidSafEntry>& entries)
{
    entries.clear();

    JNIEnv* environment = nullptr;
    jobject activity = nullptr;
    jclass activityClass = nullptr;
    if (!GetActivity(environment, activity, activityClass))
        return false;

    jmethodID method = environment->GetMethodID(
        activityClass, "listGameDataDirectory", "(Ljava/lang/String;)[Ljava/lang/String;");
    if (!method || ClearPendingException(environment, "directory method lookup"))
    {
        environment->DeleteLocalRef(activityClass);
        environment->DeleteLocalRef(activity);
        return false;
    }

    jstring path = environment->NewStringUTF(relativePath ? relativePath : "");
    auto result = static_cast<jobjectArray>(environment->CallObjectMethod(activity, method, path));
    environment->DeleteLocalRef(path);
    if (ClearPendingException(environment, "directory listing") || !result)
    {
        environment->DeleteLocalRef(activityClass);
        environment->DeleteLocalRef(activity);
        return false;
    }

    const jsize count = environment->GetArrayLength(result);
    if (count % 3 != 0)
    {
        __android_log_print(ANDROID_LOG_ERROR, LogTag, "Malformed SAF directory result: %d fields", count);
        environment->DeleteLocalRef(result);
        environment->DeleteLocalRef(activityClass);
        environment->DeleteLocalRef(activity);
        return false;
    }

    std::vector<std::string> fields;
    fields.reserve(static_cast<size_t>(count));
    for (jsize index = 0; index < count; ++index)
    {
        auto value = static_cast<jstring>(environment->GetObjectArrayElement(result, index));
        if (!value)
            continue;

        const char* utf = environment->GetStringUTFChars(value, nullptr);
        if (utf)
        {
            fields.emplace_back(utf);
            environment->ReleaseStringUTFChars(value, utf);
        }
        environment->DeleteLocalRef(value);
    }

    environment->DeleteLocalRef(result);
    environment->DeleteLocalRef(activityClass);
    environment->DeleteLocalRef(activity);
    if (ClearPendingException(environment, "directory result conversion"))
        return false;
    if (fields.size() != static_cast<size_t>(count))
    {
        __android_log_write(ANDROID_LOG_ERROR, LogTag, "Could not convert all SAF directory fields");
        return false;
    }

    entries.reserve(fields.size() / 3);
    for (size_t index = 0; index < fields.size(); index += 3)
    {
        AndroidSafEntry entry;
        entry.directory = fields[index] == "d";
        entry.size = std::strtoll(fields[index + 1].c_str(), nullptr, 10);
        entry.name = std::move(fields[index + 2]);
        entries.push_back(std::move(entry));
    }
    return true;
}

int AndroidSafOpenFile(const char* relativePath)
{
    JNIEnv* environment = nullptr;
    jobject activity = nullptr;
    jclass activityClass = nullptr;
    if (!GetActivity(environment, activity, activityClass))
        return -1;

    jmethodID method = environment->GetMethodID(activityClass, "openGameDataFile", "(Ljava/lang/String;)I");
    if (!method || ClearPendingException(environment, "open method lookup"))
    {
        environment->DeleteLocalRef(activityClass);
        environment->DeleteLocalRef(activity);
        return -1;
    }

    jstring path = environment->NewStringUTF(relativePath ? relativePath : "");
    const jint descriptor = environment->CallIntMethod(activity, method, path);
    environment->DeleteLocalRef(path);
    const bool failed = ClearPendingException(environment, "file open");
    environment->DeleteLocalRef(activityClass);
    environment->DeleteLocalRef(activity);
    return failed ? -1 : descriptor;
}

bool AndroidSafSyncLoose(const char* prefix)
{
    JNIEnv* environment = nullptr;
    jobject activity = nullptr;
    jclass activityClass = nullptr;
    if (!GetActivity(environment, activity, activityClass))
        return false;
    jmethodID method = environment->GetMethodID(activityClass, "syncLooseGameData", "(Ljava/lang/String;)Z");
    bool success = false;
    if (method)
    {
        jstring path = environment->NewStringUTF(prefix);
        if (path)
        {
            success = environment->CallBooleanMethod(activity, method, path) == JNI_TRUE;
            environment->DeleteLocalRef(path);
        }
    }
    const bool failed = ClearPendingException(environment, "gamedata sync");
    environment->DeleteLocalRef(activityClass);
    environment->DeleteLocalRef(activity);
    return success && !failed;
}

void AndroidTextureProgress(int done, int total)
{
    JNIEnv* env = nullptr;
    jobject activity = nullptr;
    jclass cls = nullptr;
    if (!GetActivity(env, activity, cls))
        return;
    jmethodID method = env->GetMethodID(cls, "textureProgress", "(II)V");
    if (method)
        env->CallVoidMethod(activity, method, done, total);
    ClearPendingException(env, "texture progress");
    env->DeleteLocalRef(cls);
    env->DeleteLocalRef(activity);
}

// Loading, network spawn and GLES present run on the SDL main thread.
namespace
{
thread_local int worldFramesLeft = 0;
thread_local int worldObjects = 0;
thread_local Uint32 lastWorldReport = 0;
}
void AndroidBeginWorldProgress()
{
    worldFramesLeft = 12;
    worldObjects = 0;
    lastWorldReport = SDL_GetTicks();
    AndroidTextureProgress(0, -1);
}
void AndroidWorldObjectReady()
{
    if (!worldFramesLeft)
        return;
    ++worldObjects;
    worldFramesLeft = 12;
    const Uint32 now = SDL_GetTicks();
    if (now - lastWorldReport >= 400)
    {
        AndroidTextureProgress(worldObjects, -1);
        lastWorldReport = now;
    }
}
void AndroidWorldPresented()
{
    if (worldFramesLeft && --worldFramesLeft == 0)
        AndroidTextureProgress(0, 0);
}

void AndroidNotifyFirstFrame()
{
    JNIEnv* environment = nullptr;
    jobject activity = nullptr;
    jclass activityClass = nullptr;
    if (!GetActivity(environment, activity, activityClass))
        return;
    jmethodID method = environment->GetMethodID(activityClass, "firstFrameReady", "()V");
    if (method)
        environment->CallVoidMethod(activity, method);
    ClearPendingException(environment, "first frame notification");
    environment->DeleteLocalRef(activityClass);
    environment->DeleteLocalRef(activity);
}

void AndroidSetPreparationTarget(JNIEnv* env, jobject target)
{
    preparationEnv = env;
    preparationTarget = target;
}


namespace
{
std::vector<AndroidLooseAsset> lazyAssets;
std::vector<unsigned char> localAssets;
std::mutex fetchMutex;
}

bool AndroidLoadAssetIndex(const char* profile)
{
    std::ifstream in(std::string(profile) + "/assets-v1");
    if (!in) return false;
    lazyAssets.clear();
    std::string line;
    while (std::getline(in, line))
    {
        const auto a = line.find('\t');
        const auto b = line.find('\t', a + 1);
        const auto c = line.find('\t', b + 1);
        if (a == std::string::npos || b == std::string::npos || c == std::string::npos)
            return false;
        AndroidLooseAsset asset;
        asset.name = line.substr(b + 1, c - b - 1);
        asset.document = line.substr(c + 1);
        asset.size = static_cast<std::uint32_t>(std::strtoul(line.c_str(), nullptr, 10));
        asset.modified = std::strtoll(line.c_str() + a + 1, nullptr, 10);
        if (asset.name.empty() || asset.name[0] == '/' || asset.name.find("../") != std::string::npos ||
            asset.name.find('\\') != std::string::npos || asset.document.empty() || !asset.size)
            return false;
        lazyAssets.push_back(std::move(asset));
    }
    localAssets.assign(lazyAssets.size(), 0);
    __android_log_print(ANDROID_LOG_INFO, LogTag, "Deferred file index: %zu", lazyAssets.size());
    return in.eof();
}

const std::vector<AndroidLooseAsset>& AndroidAssetIndex() { return lazyAssets; }

bool AndroidFetchAsset(std::uint32_t oneBasedIndex)
{
    const size_t index = oneBasedIndex - 1;
    if (index >= lazyAssets.size()) return false;
    std::lock_guard<std::mutex> lock(fetchMutex);
    if (localAssets[index]) return true;
    const auto& asset = lazyAssets[index];
    JNIEnv* env = nullptr;
    jobject activity = nullptr;
    jclass cls = nullptr;
    if (!GetActivity(env, activity, cls)) return false;
    jmethodID method = env->GetMethodID(cls, "fetchAsset", "(Ljava/lang/String;Ljava/lang/String;JJ)Z");
    bool ok = false;
    if (method)
    {
        jstring name = env->NewStringUTF(asset.name.c_str());
        jstring id = name ? env->NewStringUTF(asset.document.c_str()) : nullptr;
        if (id)
            ok = env->CallBooleanMethod(activity, method, name, id,
                static_cast<jlong>(asset.size), static_cast<jlong>(asset.modified)) == JNI_TRUE;
        if (id) env->DeleteLocalRef(id);
        if (name) env->DeleteLocalRef(name);
    }
    if (ClearPendingException(env, "deferred asset")) ok = false;
    env->DeleteLocalRef(cls);
    env->DeleteLocalRef(activity);
    localAssets[index] = ok;
    return ok;
}
