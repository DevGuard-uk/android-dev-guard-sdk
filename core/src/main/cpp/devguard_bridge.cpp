#include <jni.h>
#include <cstring>
#include <string>
#include <vector>
#include "devguard_core.h"

static const char B64[] =
    "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

static std::string base64Encode(const char* data, size_t len) {
    std::string out;
    out.reserve(((len + 2) / 3) * 4);
    for (size_t i = 0; i < len; i += 3) {
        const unsigned a = static_cast<unsigned char>(data[i]);
        const unsigned b = (i + 1 < len) ? static_cast<unsigned char>(data[i + 1]) : 0;
        const unsigned c = (i + 2 < len) ? static_cast<unsigned char>(data[i + 2]) : 0;
        out.push_back(B64[a >> 2]);
        out.push_back(B64[((a & 0x03) << 4) | (b >> 4)]);
        out.push_back((i + 1 < len) ? B64[((b & 0x0f) << 2) | (c >> 6)] : '=');
        out.push_back((i + 2 < len) ? B64[c & 0x3f] : '=');
    }
    return out;
}

static bool base64Decode(const char* input, std::vector<char>& out) {
    auto val = [](char c) -> int {
        if (c >= 'A' && c <= 'Z') return c - 'A';
        if (c >= 'a' && c <= 'z') return c - 'a' + 26;
        if (c >= '0' && c <= '9') return c - '0' + 52;
        if (c == '+') return 62;
        if (c == '/') return 63;
        if (c == '=') return -2;
        return -1;
    };

    out.clear();
    int quad[4];
    int qi = 0;
    for (const char* p = input; *p; ++p) {
        const int v = val(*p);
        if (v == -1) continue;
        if (v == -2) {
            quad[qi++] = 0;
        } else {
            quad[qi++] = v;
        }
        if (qi == 4) {
            out.push_back(static_cast<char>((quad[0] << 2) | (quad[1] >> 4)));
            if (*(p - 1) != '=' && *(p) != '=') {
                out.push_back(static_cast<char>(((quad[1] & 0x0f) << 4) | (quad[2] >> 2)));
            }
            if (*(p) != '=') {
                out.push_back(static_cast<char>(((quad[2] & 0x03) << 6) | quad[3]));
            }
            qi = 0;
        }
    }
    return !out.empty() || (input && input[0] == '\0');
}

static void tokenScramble(const char* input, char* output, size_t len) {
    static const uint8_t TM[] = {
        0xF1, 0x3A, 0xC7, 0x82, 0x5E, 0xD9, 0x44, 0xAB,
        0x67, 0x1D, 0xB8, 0x93, 0x4F, 0xE6, 0x2C, 0x70
    };
    for (size_t i = 0; i < len; i++) {
        output[i] = static_cast<char>(static_cast<uint8_t>(input[i]) ^ TM[i % 16]);
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_uk_devguard_core_NativeBridge_generateSignatureNative(
        JNIEnv* env,
        jobject,
        jstring projectId,
        jlong timestamp) {
    const char* project_id_c = env->GetStringUTFChars(projectId, 0);
    char output[65];
    dg_x9(project_id_c, (long long)timestamp, output);
    env->ReleaseStringUTFChars(projectId, project_id_c);
    return env->NewStringUTF(output);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_uk_devguard_core_NativeBridge_verifyResponseNative(
        JNIEnv* env,
        jobject,
        jstring responseBody,
        jstring signature) {
    const char* response_body_c = env->GetStringUTFChars(responseBody, 0);
    const char* signature_c = env->GetStringUTFChars(signature, 0);
    int result = dg_v2(response_body_c, signature_c);
    env->ReleaseStringUTFChars(responseBody, response_body_c);
    env->ReleaseStringUTFChars(signature, signature_c);
    return result == 1 ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_uk_devguard_core_NativeBridge_secureSaveTokenNative(
        JNIEnv* env,
        jobject,
        jstring token) {
    const char* token_c = env->GetStringUTFChars(token, 0);
    const size_t len = strlen(token_c);
    char output[512];
    if (len >= sizeof(output)) {
        env->ReleaseStringUTFChars(token, token_c);
        return env->NewStringUTF("");
    }
    tokenScramble(token_c, output, len);
    env->ReleaseStringUTFChars(token, token_c);
    const std::string encoded = base64Encode(output, len);
    return env->NewStringUTF(encoded.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_uk_devguard_core_NativeBridge_secureGetTokenNative(
        JNIEnv* env,
        jobject,
        jstring scrambled) {
    const char* scrambled_c = env->GetStringUTFChars(scrambled, 0);
    std::vector<char> decoded;
    char output[512];

    if (base64Decode(scrambled_c, decoded) && !decoded.empty()) {
        if (decoded.size() >= sizeof(output)) {
            env->ReleaseStringUTFChars(scrambled, scrambled_c);
            return env->NewStringUTF("");
        }
        tokenScramble(decoded.data(), output, decoded.size());
        output[decoded.size()] = '\0';
        env->ReleaseStringUTFChars(scrambled, scrambled_c);
        return env->NewStringUTF(output);
    }

    dg_g4(scrambled_c, output);
    env->ReleaseStringUTFChars(scrambled, scrambled_c);
    return env->NewStringUTF(output);
}

extern "C" JNIEXPORT jstring JNICALL
Java_uk_devguard_core_NativeBridge_hashSha256Native(
        JNIEnv* env,
        jobject,
        jstring input) {
    const char* input_c = env->GetStringUTFChars(input, 0);
    char output[65];
    dg_h5(input_c, output);
    env->ReleaseStringUTFChars(input, input_c);
    return env->NewStringUTF(output);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_uk_devguard_core_NativeBridge_xorTransformNative(
        JNIEnv* env,
        jobject,
        jbyteArray input,
        jbyteArray key) {
    jsize input_len = env->GetArrayLength(input);
    jsize key_len = env->GetArrayLength(key);
    jbyte* input_bytes = env->GetByteArrayElements(input, nullptr);
    jbyte* key_bytes = env->GetByteArrayElements(key, nullptr);

    char* input_c = reinterpret_cast<char*>(input_bytes);
    char* key_c = reinterpret_cast<char*>(key_bytes);
    char* output = new char[input_len + 1];
    dg_x6(input_c, (size_t)input_len, key_c, (size_t)key_len, output);

    jbyteArray result = env->NewByteArray(input_len);
    env->SetByteArrayRegion(result, 0, input_len, reinterpret_cast<jbyte*>(output));

    env->ReleaseByteArrayElements(input, input_bytes, JNI_ABORT);
    env->ReleaseByteArrayElements(key, key_bytes, JNI_ABORT);
    delete[] output;
    return result;
}

extern "C" JNIEXPORT jint JNICALL
Java_uk_devguard_core_NativeBridge_evaluatePolicyNative(
        JNIEnv* env,
        jobject,
        jint blockEmulators,
        jint isPhysical,
        jint isCompromised) {
    return dg_e1(blockEmulators, isPhysical, isCompromised);
}

extern "C" JNIEXPORT jint JNICALL
Java_uk_devguard_core_NativeBridge_getTotalRamMbNative(JNIEnv*, jobject) {
    return dg_r8();
}

extern "C" JNIEXPORT jstring JNICALL
Java_uk_devguard_core_NativeBridge_defaultStatusUrlNative(JNIEnv* env, jobject) {
    char output[128];
    dg_u1(output);
    return env->NewStringUTF(output);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_uk_devguard_core_NativeBridge_isAllowedStatusUrlNative(
        JNIEnv* env,
        jobject,
        jstring url) {
    const char* url_c = env->GetStringUTFChars(url, 0);
    int result = dg_u2(url_c);
    env->ReleaseStringUTFChars(url, url_c);
    return result == 1 ? JNI_TRUE : JNI_FALSE;
}
