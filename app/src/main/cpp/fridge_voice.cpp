#include <android/asset_manager_jni.h>
#include <jni.h>
#include <whisper.h>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <fstream>
#include <memory>
#include <string>
#include <thread>
#include <vector>

static jbyteArray error(JNIEnv *env, const char *message) {
    env->ThrowNew(env->FindClass("java/io/IOException"), message);
    return nullptr;
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_app_aipages_FridgeVoice_decode(JNIEnv *env, jclass, jobject assets, jstring path, jstring language) {
    const char *filename = env->GetStringUTFChars(path, nullptr);
    std::ifstream input(filename, std::ios::binary | std::ios::ate);
    env->ReleaseStringUTFChars(path, filename);
    const auto bytes = input.tellg();
    if (bytes <= 0 || bytes > 16000 * 2 * 120 || bytes % 2)
        return error(env, "The voice recording could not be read.");
    std::vector<int16_t> pcm(static_cast<size_t>(bytes) / 2);
    input.seekg(0);
    if (!input.read(reinterpret_cast<char *>(pcm.data()), bytes))
        return error(env, "The recording is incomplete.");
    if (std::none_of(pcm.begin(), pcm.end(), [](int s) { return std::abs(s) > 30; }))
        return env->NewByteArray(0);
    std::vector<float> samples;
    samples.reserve(pcm.size());
    for (auto s : pcm) samples.push_back(s / 32768.0f);

    auto manager = AAssetManager_fromJava(env, assets);
    std::unique_ptr<AAsset, decltype(&AAsset_close)> model(
        AAssetManager_open(manager, "voice/base-q5_1.bin", AASSET_MODE_BUFFER), AAsset_close);
    if (!model || !AAsset_getBuffer(model.get())) return error(env, "The bundled voice model is unavailable.");
    auto options = whisper_context_default_params();
    options.use_gpu = false;
    std::unique_ptr<whisper_context, decltype(&whisper_free)> ctx(
        whisper_init_from_buffer_with_params(const_cast<void *>(AAsset_getBuffer(model.get())),
            AAsset_getLength(model.get()), options), whisper_free);
    if (!ctx) return error(env, "Could not load the voice model.");
    model.reset();
    auto params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    const char *tag = env->GetStringUTFChars(language, nullptr);
    std::string lang(tag);
    env->ReleaseStringUTFChars(language, tag);
    params.language = lang.c_str();
    params.translate = false;
    params.no_context = true;
    params.n_threads = std::clamp(std::thread::hardware_concurrency(), 1u, 4u);
    params.print_progress = params.print_realtime = params.print_timestamps = false;
    params.suppress_nst = true;
    if (whisper_full(ctx.get(), params, samples.data(), samples.size()) != 0)
        return error(env, "Could not transcribe the recording.");
    std::string text;
    for (int i = 0; i < whisper_full_n_segments(ctx.get()); ++i)
        text += whisper_full_get_segment_text(ctx.get(), i);
    auto result = env->NewByteArray(static_cast<jsize>(text.size()));
    if (result) env->SetByteArrayRegion(result, 0, static_cast<jsize>(text.size()),
                                         reinterpret_cast<const jbyte *>(text.data()));
    return result;
}
