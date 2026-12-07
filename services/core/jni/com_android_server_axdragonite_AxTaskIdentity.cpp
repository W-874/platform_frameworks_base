/* SPDX-License-Identifier: Apache-2.0 */
#include <android-base/unique_fd.h>
#include <dirent.h>
#include <fcntl.h>
#include <nativehelper/JNIHelp.h>
#include <unistd.h>

#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <utility>
#include <vector>

namespace android {
namespace {
using base::unique_fd;

struct State {
    uint64_t affinity, startTicks;
    int32_t policy, priority, nice, tid, tgid;
    uint32_t uid;
    char comm[16];
};
struct Change { State expected, desired; };
static_assert(sizeof(State) == 56);
static_assert(sizeof(Change) == 112);
enum Operation : uint32_t { AFFINITY, NICE, POLICY, SAME, GROUP };
struct Request { uint32_t operation; int32_t otherFd; Change change; };
static_assert(sizeof(Request) == 120);

bool readState(int fd, State* state) {
    return read(fd, state, sizeof(*state)) == static_cast<ssize_t>(sizeof(*state));
}

bool match(int fd, Operation op, int other) {
    Request request{};
    request.operation = op;
    request.otherFd = other;
    return write(fd, &request, sizeof(request)) == static_cast<ssize_t>(sizeof(request));
}

jintArray openProcess(JNIEnv* env, jclass, jint pid, jint uid) {
    if (pid <= 0 || uid < 0) return nullptr;
    char path[64];
    snprintf(path, sizeof(path), "/proc/%d", pid);
    unique_fd dir(open(path, O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW));
    if (dir.get() < 0) return nullptr;
    unique_fd fd(openat(dir.get(), "ax_placement", O_RDWR | O_CLOEXEC | O_NOFOLLOW));
    State state{};
    if (fd.get() < 0 || !readState(fd.get(), &state) || state.tid != pid ||
        state.tgid != pid || state.uid != static_cast<uint32_t>(uid)) return nullptr;
    jintArray result = env->NewIntArray(2);
    if (!result) return nullptr;
    jint fds[] = {dir.get(), fd.get()};
    env->SetIntArrayRegion(result, 0, 2, fds);
    if (env->ExceptionCheck()) return nullptr;
    // Java now owns the descriptors whose numbers were copied into result.
    (void)dir.release();
    (void)fd.release();
    return result;
}

jintArray listThreads(JNIEnv* env, jclass, jint dir, jint process) {
    State state{};
    if (!readState(process, &state)) return nullptr;
    unique_fd taskdir(openat(dir, "task", O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW));
    if (taskdir.get() < 0) return nullptr;
    DIR* stream = base::Fdopendir(std::move(taskdir));
    if (!stream) return nullptr;
    std::vector<jint> tids;
    while (dirent* entry = readdir(stream)) {
        char* end;
        long tid = strtol(entry->d_name, &end, 10);
        if (!*end && tid > 0 && tid <= INT32_MAX) tids.push_back(tid);
    }
    closedir(stream);
    jintArray result = env->NewIntArray(tids.size());
    if (result) env->SetIntArrayRegion(result, 0, tids.size(), tids.data());
    return result;
}

jint openThread(JNIEnv*, jclass, jint dir, jint process, jint tid) {
    if (tid <= 0) return -1;
    char path[64];
    snprintf(path, sizeof(path), "task/%d/ax_placement", tid);
    unique_fd fd(openat(dir, path, O_RDWR | O_CLOEXEC | O_NOFOLLOW));
    State state{};
    if (fd.get() < 0 || !match(fd.get(), GROUP, process) || !readState(fd.get(), &state) ||
        state.tid != tid) return -1;
    return fd.release();
}

jlongArray getState(JNIEnv* env, jclass, jint fd) {
    State state{};
    if (!readState(fd, &state)) return nullptr;
    jlong values[] = {static_cast<jlong>(state.affinity), state.nice, state.policy,
                      state.priority, static_cast<jlong>(state.startTicks)};
    jlongArray result = env->NewLongArray(5);
    if (result) env->SetLongArrayRegion(result, 0, 5, values);
    return result;
}

jstring getComm(JNIEnv* env, jclass, jint fd) {
    State state{};
    if (!readState(fd, &state)) return nullptr;
    // Linux task names may contain arbitrary bytes. The role matcher only needs ASCII.
    for (char& c : state.comm) if (static_cast<unsigned char>(c) >= 128) c = '?';
    state.comm[sizeof(state.comm) - 1] = '\0';
    return env->NewStringUTF(state.comm);
}

jboolean change(JNIEnv* env, jclass, jint fd, jint op, jlongArray expected, jlongArray desired) {
    if (env->GetArrayLength(expected) != 5 || env->GetArrayLength(desired) != 5) return false;
    jlong before[5], after[5];
    env->GetLongArrayRegion(expected, 0, 5, before);
    env->GetLongArrayRegion(desired, 0, 5, after);
    if (env->ExceptionCheck()) return false;
    if (op < static_cast<int>(AFFINITY) || op > static_cast<int>(POLICY)) return false;
    Request request{};
    request.operation = op;
    Change& c = request.change;
    c.expected.affinity = before[0];
    c.expected.nice = before[1];
    c.expected.policy = before[2];
    c.expected.priority = before[3];
    c.desired.affinity = after[0];
    c.desired.nice = after[1];
    c.desired.policy = after[2];
    c.desired.priority = after[3];
    return write(fd, &request, sizeof(request)) == static_cast<ssize_t>(sizeof(request));
}

jboolean same(JNIEnv*, jclass, jint fd, jint other) { return match(fd, SAME, other); }
void closeFd(JNIEnv*, jclass, jint fd) { if (fd >= 0) close(fd); }

const JNINativeMethod methods[] = {
        {"nativeOpenProcess", "(II)[I", (void*)openProcess},
        {"nativeListThreads", "(II)[I", (void*)listThreads},
        {"nativeOpenThread", "(III)I", (void*)openThread},
        {"nativeGetState", "(I)[J", (void*)getState},
        {"nativeGetComm", "(I)Ljava/lang/String;", (void*)getComm},
        {"nativeChange", "(II[J[J)Z", (void*)change},
        {"nativeSame", "(II)Z", (void*)same},
        {"nativeClose", "(I)V", (void*)closeFd},
};
} // namespace

int register_android_server_axdragonite_AxTaskIdentity(JNIEnv* env) {
    return jniRegisterNativeMethods(env, "com/android/server/axdragonite/AxTaskIdentity",
                                    methods, sizeof(methods) / sizeof(methods[0]));
}
} // namespace android
