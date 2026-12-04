/* Copyright (c) 2013 Alan Woolley
 *
 * Permission is hereby granted, free of charge, to any person obtaining
 * a copy of this software and associated documentation files (the
 * "Software"), to deal in the Software without restriction, including
 * without limitation the rights to use, copy, modify, merge, publish,
 * distribute, sublicense, and/or sell copies of the Software, and to
 * permit persons to whom the Software is furnished to do so, subject to
 * the following conditions:
 *
 * The above copyright notice and this permission notice shall be
 * included in all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND,
 * EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF
 * MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND
 * NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE
 * LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION
 * OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION
 * WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */

#include "native_interface.hpp"

#include <algorithm>
#include <android/log.h>
#include <boost/algorithm/string/predicate.hpp>
#include <map>
#include <stdexcept>
#include <vector>
#include <unistd.h>

namespace {
int installerFd = -1;
std::map<std::string, int> slices;
JNIEnv *serviceEnv = nullptr;
jobject service = nullptr;
long gogId;
std::string name;
std::string version;

struct ExtractionScope {
  ~ExtractionScope() {
    installerFd = -1;
    slices.clear();
    serviceEnv = nullptr;
    service = nullptr;
  }
};

std::string utf8(JNIEnv *env, jstring value) {
  const char *chars = env->GetStringUTFChars(value, nullptr);
  if (!chars) return {};
  std::string result(chars);
  env->ReleaseStringUTFChars(value, chars);
  return result;
}

jmethodID method(jobject object, const char *name, const char *signature) {
  jclass cls = serviceEnv->GetObjectClass(object);
  jmethodID result = serviceEnv->GetMethodID(cls, name, signature);
  serviceEnv->DeleteLocalRef(cls);
  return result;
}

void checkOutputException() {
  if (serviceEnv->ExceptionCheck()) {
    serviceEnv->ExceptionDescribe();
    serviceEnv->ExceptionClear();
    throw std::runtime_error("Android could not write extracted output");
  }
}
}

int installerDescriptor() {
  return installerFd;
}

int sliceDescriptor(const std::string &filename) {
  auto exact = slices.find(filename);
  if (exact != slices.end()) return exact->second;
  auto match = std::find_if(slices.begin(), slices.end(), [&](const auto &entry) {
    return boost::iequals(entry.first, filename);
  });
  return match == slices.end() ? -1 : match->second;
}

extern "C" JNIEXPORT jint JNICALL
Java_uk_co_armedpineapple_innoextract_service_ExtractService_nativeExtract(
    JNIEnv *env, jobject obj, jint fd, jstring filename, jstring target,
    jobjectArray sliceNames, jintArray sliceFds, jboolean verify) {
  ExtractionScope scope;
  serviceEnv = env;
  service = obj;
  installerFd = fd;
  if (lseek(fd, 0, SEEK_SET) < 0) {
    reportExtractionError("The installer is not seekable. Select a copy saved on this device.");
    return -1;
  }
  std::string installer = "./" + utf8(env, filename);
  std::string directory = utf8(env, target);
  jsize size = env->GetArrayLength(sliceFds);
  if (size != env->GetArrayLength(sliceNames)) return -1;
  std::vector<jint> descriptors(size);
  if (size) env->GetIntArrayRegion(sliceFds, 0, size, descriptors.data());
  for (jsize i = 0; i < size; ++i) {
    auto name = static_cast<jstring>(env->GetObjectArrayElement(sliceNames, i));
    slices.emplace(utf8(env, name), descriptors[i]);
    env->DeleteLocalRef(name);
  }
  std::string args[] = {"innoextract", verify ? "-t" : "-e", "-d", directory,
                        "-T", "none", "-p0", "-c0", "--", installer};
  std::vector<char *> argv;
  for (auto &arg : args) argv.push_back(&arg[0]);
  return main(argv.size(), argv.data());
}

extern "C" JNIEXPORT jobject JNICALL
Java_uk_co_armedpineapple_innoextract_service_ExtractService_nativeCheck(
    JNIEnv *env, jobject obj, jint fd) {
  ExtractionScope scope;
  installerFd = fd;
  gogId = -1;
  version.clear();
  name.clear();
  char program[] = "innoextract";
  char option[] = "--info";
  char installer[] = "./installer.exe";
  char *argv[] = {program, option, installer};
  int result;
  try {
    result = main(3, argv);
  } catch (const std::exception &error) {
    __android_log_print(ANDROID_LOG_ERROR, "innoextract", "Installer validation: %s", error.what());
    auto exception = env->FindClass("java/io/IOException");
    if (exception) env->ThrowNew(exception, "Could not read the installer metadata.");
    return nullptr;
  }

  jclass cls = env->FindClass("uk/co/armedpineapple/innoextract/service/InnoValidationResult");
  if (!cls) return nullptr;
  jmethodID constructor = env->GetMethodID(cls, "<init>", "(ZJ[B[B)V");
  if (!constructor) return nullptr;
  jbyteArray nameArray = env->NewByteArray(name.size());
  if (!nameArray) return nullptr;
  env->SetByteArrayRegion(nameArray, 0, name.size(), reinterpret_cast<const jbyte *>(name.data()));
  jbyteArray versionArray = env->NewByteArray(version.size());
  if (!versionArray) return nullptr;
  env->SetByteArrayRegion(versionArray, 0, version.size(),
                          reinterpret_cast<const jbyte *>(version.data()));
  return env->NewObject(cls, constructor, jboolean(result == 0), jlong(gogId),
                        nameArray, versionArray);
}

jobject getOutputFile(const std::string &path) {
  jmethodID create = method(service, "newFile",
                            "([B)Luk/co/armedpineapple/innoextract/service/OutputFile;");
  jbyteArray bytes = serviceEnv->NewByteArray(path.size());
  serviceEnv->SetByteArrayRegion(bytes, 0, path.size(),
                                 reinterpret_cast<const jbyte *>(path.data()));
  jobject file = serviceEnv->CallObjectMethod(service, create, bytes);
  serviceEnv->DeleteLocalRef(bytes);
  checkOutputException();
  return file;
}

void closeFileProxy(const jobject &file) {
  serviceEnv->CallVoidMethod(file, method(file, "close", "()V"));
  serviceEnv->DeleteLocalRef(file);
  checkOutputException();
}

void discardFileProxy(const jobject &file) {
  jmethodID discard = method(service, "discardOutputFile",
                             "(Luk/co/armedpineapple/innoextract/service/OutputFile;)V");
  serviceEnv->CallVoidMethod(service, discard, file);
  serviceEnv->DeleteLocalRef(file);
  if (serviceEnv->ExceptionCheck()) serviceEnv->ExceptionClear();
}

std::string getFileProxyPath(const jobject &file) {
  auto bytes = static_cast<jbyteArray>(
      serviceEnv->CallObjectMethod(file, method(file, "getPathUtf8", "()[B")));
  checkOutputException();
  std::string result(serviceEnv->GetArrayLength(bytes), '\0');
  serviceEnv->GetByteArrayRegion(bytes, 0, result.size(), reinterpret_cast<jbyte *>(&result[0]));
  serviceEnv->DeleteLocalRef(bytes);
  return result;
}

void updateGogId(const std::string &id) {
  gogId = std::stol(id);
}

void updateName(const std::string &value) {
  name = value;
}

void updateVersion(const std::string &value) {
  version = value;
}

void updateProgress(uint64_t extracted, uint64_t total) {
  if (serviceEnv) {
    serviceEnv->CallVoidMethod(service, method(service, "updateProgress", "(JJ)V"),
                               jlong(extracted), jlong(total));
    checkOutputException();
  }
}

void updateCurrentFile(const std::string &file) {
  if (serviceEnv) {
    jstring value = serviceEnv->NewStringUTF(file.c_str());
    serviceEnv->CallVoidMethod(service, method(service, "updateCurrentFile", "(Ljava/lang/String;)V"),
                               value);
    serviceEnv->DeleteLocalRef(value);
  }
}

void reportExtractionError(const std::string &message) {
  if (!serviceEnv) return;
  jbyteArray bytes = serviceEnv->NewByteArray(message.size());
  if (!bytes) {
    serviceEnv->ExceptionClear();
    return;
  }
  serviceEnv->SetByteArrayRegion(bytes, 0, message.size(),
                                 reinterpret_cast<const jbyte *>(message.data()));
  serviceEnv->CallVoidMethod(service, method(service, "reportExtractionError", "([B)V"), bytes);
  serviceEnv->DeleteLocalRef(bytes);
  if (serviceEnv->ExceptionCheck()) serviceEnv->ExceptionClear();
}
