#include <jni.h>
#include <sys/socket.h>
#include <sys/ioctl.h>
#include <net/if.h>
#include <ifaddrs.h>
#include <unistd.h>
#include <cerrno>
#include <cstdio>
#include <cstring>
#include <string>
#include <set>

static bool isEthernetName(const char* name) {
    if (name == nullptr) return false;
    return std::strncmp(name, "eth", 3) == 0 ||
           std::strncmp(name, "en", 2) == 0;
}

static bool readMacForInterface(int fd, const char* name, char* output, size_t size,
                                int* errorCode) {
    struct ifreq request{};
    std::strncpy(request.ifr_name, name, IFNAMSIZ - 1);
    request.ifr_name[IFNAMSIZ - 1] = '\0';

    if (ioctl(fd, SIOCGIFHWADDR, &request) != 0) {
        if (errorCode) *errorCode = errno;
        return false;
    }

    const unsigned char* mac =
        reinterpret_cast<const unsigned char*>(request.ifr_hwaddr.sa_data);

    bool allZero = true;
    for (int i = 0; i < 6; ++i) {
        if (mac[i] != 0) allZero = false;
    }
    if (allZero) {
        if (errorCode) *errorCode = 99;
        return false;
    }

    std::snprintf(output, size, "%02X:%02X:%02X:%02X:%02X:%02X",
                  mac[0], mac[1], mac[2], mac[3], mac[4], mac[5]);
    return true;
}

extern "C" JNIEXPORT jstring JNICALL
Java_tw_com_huangyi_apkmarket_MainActivity_nativeReadEthernetMac(
        JNIEnv* env, jobject /* thiz */) {
    const int fd = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    if (fd < 0) {
        char error[96];
        std::snprintf(error, sizeof(error), "ERR:socket errno=%d (%s)",
                      errno, std::strerror(errno));
        return env->NewStringUTF(error);
    }

    char output[18] = {0};
    int lastError = 0;

    // Prefer the known Ethernet interface.
    if (readMacForInterface(fd, "eth0", output, sizeof(output), &lastError)) {
        close(fd);
        return env->NewStringUTF(output);
    }

    // Some vendor kernels expose Ethernet under another eth*/en* name.
    struct ifaddrs* addresses = nullptr;
    std::set<std::string> tried;
    tried.insert("eth0");

    if (getifaddrs(&addresses) == 0 && addresses != nullptr) {
        for (struct ifaddrs* item = addresses; item != nullptr; item = item->ifa_next) {
            if (!item->ifa_name || !isEthernetName(item->ifa_name)) continue;
            if (!tried.insert(item->ifa_name).second) continue;

            if (readMacForInterface(fd, item->ifa_name, output, sizeof(output), &lastError)) {
                freeifaddrs(addresses);
                close(fd);
                return env->NewStringUTF(output);
            }
        }
        freeifaddrs(addresses);
    } else if (lastError == 0) {
        lastError = errno;
    }

    close(fd);
    char error[160];
    std::snprintf(error, sizeof(error),
                  "ERR:eth0/eth*/en* SIOCGIFHWADDR errno=%d (%s)",
                  lastError, lastError == 99 ? "zero MAC" : std::strerror(lastError));
    return env->NewStringUTF(error);
}

// Native Ethernet-only reader; never enumerates wlan/wifi interfaces.
