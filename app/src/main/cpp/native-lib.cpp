#include <jni.h>
#include <string>
#include <vector>
#include <cstdlib>
#include <cstring>
#include <unistd.h>
#include <fcntl.h>
#include "node.h"

static std::string toStd(JNIEnv* env, jstring s) {
    const char* c = env->GetStringUTFChars(s, nullptr);
    std::string r(c ? c : "");
    if (c) env->ReleaseStringUTFChars(s, c);
    return r;
}

// Runs Node.js (blocks until it exits). Can be called only once per process.
extern "C" JNIEXPORT jint JNICALL
Java_com_rasel_jsserver_NodeRunner_startNode(JNIEnv* env, jclass,
                                             jobjectArray jargs, jobjectArray jenv,
                                             jstring jlog, jstring jcwd) {
    // environment variables ("KEY=VALUE")
    jsize ne = env->GetArrayLength(jenv);
    for (jsize i = 0; i < ne; i++) {
        jstring js = (jstring) env->GetObjectArrayElement(jenv, i);
        std::string kv = toStd(env, js);
        env->DeleteLocalRef(js);
        size_t p = kv.find('=');
        if (p != std::string::npos) {
            setenv(kv.substr(0, p).c_str(), kv.substr(p + 1).c_str(), 1);
        }
    }

    // stdout + stderr -> log file
    std::string logPath = toStd(env, jlog);
    int fd = open(logPath.c_str(), O_WRONLY | O_CREAT | O_TRUNC, 0644);
    if (fd >= 0) {
        dup2(fd, 1);
        dup2(fd, 2);
    }

    // working directory
    std::string cwd = toStd(env, jcwd);
    if (!cwd.empty()) chdir(cwd.c_str());

    // argv must live in ONE contiguous block (libuv requirement)
    jsize argc = env->GetArrayLength(jargs);
    std::vector<std::string> a;
    size_t total = 0;
    for (jsize i = 0; i < argc; i++) {
        jstring js = (jstring) env->GetObjectArrayElement(jargs, i);
        a.push_back(toStd(env, js));
        env->DeleteLocalRef(js);
        total += a.back().size() + 1;
    }
    char* buf = (char*) calloc(total + 1, 1);
    char** argv = (char**) calloc(argc + 1, sizeof(char*));
    char* cur = buf;
    for (jsize i = 0; i < argc; i++) {
        memcpy(cur, a[i].c_str(), a[i].size() + 1);
        argv[i] = cur;
        cur += a[i].size() + 1;
    }
    return node::Start(argc, argv);
}
