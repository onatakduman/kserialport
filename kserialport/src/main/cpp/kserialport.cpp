#include <jni.h>
#include <fcntl.h>
#include <termios.h>
#include <unistd.h>
#include <sys/types.h>
#include <sys/stat.h>
#include <android/log.h>
#include <cerrno>
#include <cstdio>
#include <cstring>

#define TAG "SerialPortJNI"
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

// Throws java.io.IOException(message). Any exception already pending (for
// example a NoSuchFieldError from GetFieldID) is cleared first, so the Kotlin
// side always gets a catchable IOException instead of an Error.
void throwIOException(JNIEnv *env, const char *message) {
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
    jclass ioException = env->FindClass("java/io/IOException");
    if (ioException != nullptr) {
        env->ThrowNew(ioException, message);
        env->DeleteLocalRef(ioException);
    }
}

void throwErrnoIOException(JNIEnv *env, const char *what, int err) {
    char message[512];
    snprintf(message, sizeof(message), "%s: %s (errno %d)", what, strerror(err), err);
    LOGE("%s", message);
    throwIOException(env, message);
}

// java.io.FileDescriptor.descriptor. Returns nullptr with an IOException
// pending when the field cannot be resolved.
jfieldID descriptorField(JNIEnv *env) {
    jclass fileDescriptorClass = env->FindClass("java/io/FileDescriptor");
    if (fileDescriptorClass == nullptr) {
        throwIOException(env, "java.io.FileDescriptor class not found");
        return nullptr;
    }
    jfieldID field = env->GetFieldID(fileDescriptorClass, "descriptor", "I");
    env->DeleteLocalRef(fileDescriptorClass);
    if (field == nullptr) {
        throwIOException(env, "java.io.FileDescriptor.descriptor field not accessible");
        return nullptr;
    }
    return field;
}

// B0 is deliberately not accepted: on a tty it means "hang up" (drop DTR),
// not a usable line speed.
speed_t getBaudRate(jint baudRate) {
    switch (baudRate) {
        case 50: return B50;
        case 75: return B75;
        case 110: return B110;
        case 134: return B134;
        case 150: return B150;
        case 200: return B200;
        case 300: return B300;
        case 600: return B600;
        case 1200: return B1200;
        case 1800: return B1800;
        case 2400: return B2400;
        case 4800: return B4800;
        case 9600: return B9600;
        case 19200: return B19200;
        case 38400: return B38400;
        case 57600: return B57600;
        case 115200: return B115200;
        case 230400: return B230400;
        case 460800: return B460800;
        case 500000: return B500000;
        case 576000: return B576000;
        case 921600: return B921600;
        case 1000000: return B1000000;
        case 1152000: return B1152000;
        case 1500000: return B1500000;
        case 2000000: return B2000000;
        case 2500000: return B2500000;
        case 3000000: return B3000000;
        case 3500000: return B3500000;
        case 4000000: return B4000000;
        default: return (speed_t) -1;
    }
}

} // namespace

extern "C" {

// Returns a FileDescriptor for the opened port. Throws IOException with the
// errno text (e.g. "Permission denied", "No such file or directory") when the
// port cannot be opened.
JNIEXPORT jobject JNICALL
Java_com_onatakduman_kserialport_SerialPortJNI_open(JNIEnv *env, jobject thiz, jstring path, jint flags) {
    if (path == nullptr) {
        throwIOException(env, "Serial port path is null");
        return nullptr;
    }

    const char *path_utf = env->GetStringUTFChars(path, nullptr);
    if (path_utf == nullptr) {
        throwIOException(env, "Failed to read serial port path");
        return nullptr;
    }

    LOGD("Opening serial port: %s with flags: %d", path_utf, flags);
    // O_NONBLOCK only so open() cannot hang waiting for carrier detect; it is
    // cleared again below. O_CLOEXEC keeps the port out of child processes
    // (e.g. the `su` helper used for chmod).
    int fd = open(path_utf, O_RDWR | O_NOCTTY | O_NONBLOCK | O_CLOEXEC | flags);
    int openErrno = errno; // save before any other call can overwrite it

    char what[320];
    snprintf(what, sizeof(what), "Cannot open %s", path_utf);
    env->ReleaseStringUTFChars(path, path_utf);

    if (fd == -1) {
        throwErrnoIOException(env, what, openErrno);
        return nullptr;
    }

    int currentFlags = fcntl(fd, F_GETFL);
    if (currentFlags != -1) {
        fcntl(fd, F_SETFL, currentFlags & ~O_NONBLOCK);
    }

    jfieldID field = descriptorField(env);
    if (field == nullptr) {
        close(fd);
        return nullptr;
    }

    jclass fileDescriptorClass = env->FindClass("java/io/FileDescriptor");
    jmethodID constructor = fileDescriptorClass == nullptr
            ? nullptr
            : env->GetMethodID(fileDescriptorClass, "<init>", "()V");
    jobject fileDescriptor = constructor == nullptr
            ? nullptr
            : env->NewObject(fileDescriptorClass, constructor);
    if (fileDescriptor == nullptr) {
        close(fd);
        throwIOException(env, "Cannot create java.io.FileDescriptor");
        return nullptr;
    }

    env->SetIntField(fileDescriptor, field, fd);
    return fileDescriptor;
}

JNIEXPORT void JNICALL
Java_com_onatakduman_kserialport_SerialPortJNI_close(JNIEnv *env, jobject thiz, jobject fileDescriptor) {
    if (fileDescriptor == nullptr) {
        LOGE("FileDescriptor is null");
        return;
    }

    jfieldID field = descriptorField(env);
    if (field == nullptr) {
        return; // IOException pending
    }

    int fd = env->GetIntField(fileDescriptor, field);
    if (fd != -1) {
        LOGD("Closing serial port: %d", fd);
        // Invalidate first so no Java code can use the number after close().
        env->SetIntField(fileDescriptor, field, -1);
        if (close(fd) == -1) {
            LOGE("Error closing fd %d: %s", fd, strerror(errno));
        }
    }
}

// Puts the port in raw mode with the requested settings and no flow control.
// Throws IOException with the reason on failure; the boolean result is kept
// for binary compatibility and is true whenever no exception is thrown.
JNIEXPORT jboolean JNICALL
Java_com_onatakduman_kserialport_SerialPortJNI_configure(JNIEnv *env, jobject thiz, jobject fileDescriptor,
                                                        jint baudRate, jint dataBits, jint stopBits, jint parity) {
    if (fileDescriptor == nullptr) {
        throwIOException(env, "FileDescriptor is null");
        return JNI_FALSE;
    }

    jfieldID field = descriptorField(env);
    if (field == nullptr) {
        return JNI_FALSE; // IOException pending
    }

    int fd = env->GetIntField(fileDescriptor, field);
    if (fd < 0) {
        throwIOException(env, "Serial port is closed (invalid file descriptor)");
        return JNI_FALSE;
    }

    struct termios cfg {};
    if (tcgetattr(fd, &cfg) == -1) {
        throwErrnoIOException(env, "tcgetattr() failed", errno);
        return JNI_FALSE;
    }

    cfmakeraw(&cfg);

    speed_t speed = getBaudRate(baudRate);
    if (speed == (speed_t) -1) {
        char message[64];
        snprintf(message, sizeof(message), "Unsupported baud rate: %d", baudRate);
        throwIOException(env, message);
        return JNI_FALSE;
    }
    if (cfsetispeed(&cfg, speed) == -1 || cfsetospeed(&cfg, speed) == -1) {
        throwErrnoIOException(env, "Cannot set baud rate", errno);
        return JNI_FALSE;
    }

    // Data bits
    cfg.c_cflag &= ~CSIZE;
    switch (dataBits) {
        case 5: cfg.c_cflag |= CS5; break;
        case 6: cfg.c_cflag |= CS6; break;
        case 7: cfg.c_cflag |= CS7; break;
        default: cfg.c_cflag |= CS8; break;
    }

    // Parity. Start from a clean state: tcgetattr() returns whatever the
    // previous user of the port left (PARODD, mark/space parity). Input parity
    // checking (INPCK) stays off as before, so bytes are passed through as-is.
    cfg.c_cflag &= ~(PARENB | PARODD);
#ifdef CMSPAR
    cfg.c_cflag &= ~CMSPAR;
#endif
    switch (parity) {
        case 1: cfg.c_cflag |= (PARENB | PARODD); break; // Odd
        case 2: cfg.c_cflag |= PARENB; break;            // Even
        default: break;                                  // None
    }

    // Stop bits
    if (stopBits == 2) {
        cfg.c_cflag |= CSTOPB;
    } else {
        cfg.c_cflag &= ~CSTOPB;
    }

    // No flow control. cfmakeraw() leaves CRTSCTS, IXOFF and IXANY as the
    // previous user of the port (ROM, another app) set them; an inherited
    // CRTSCTS makes write() block forever on a device that never raises CTS.
    cfg.c_cflag &= ~CRTSCTS;
    cfg.c_iflag &= ~(IXON | IXOFF | IXANY);

    // Enable receiver and ignore modem control lines
    cfg.c_cflag |= (CLOCAL | CREAD);

    // read() returns as soon as at least one byte is available, with whatever
    // has arrived by then; nothing waits for more bytes. (VTIME counts in
    // 100 ms steps, but Linux ignores it whenever VMIN > 0, so it stays 0.)
    cfg.c_cc[VMIN] = 1;
    cfg.c_cc[VTIME] = 0;

    if (tcsetattr(fd, TCSANOW, &cfg) == -1) {
        throwErrnoIOException(env, "tcsetattr() failed", errno);
        return JNI_FALSE;
    }

    // Drop anything buffered before the port was configured
    tcflush(fd, TCIOFLUSH);

    return JNI_TRUE;
}

}
