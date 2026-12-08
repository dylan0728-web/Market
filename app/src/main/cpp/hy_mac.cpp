#include <jni.h>
#include <sys/socket.h>
#include <sys/ioctl.h>
#include <net/if.h>
#include <unistd.h>
#include <cstdio>
#include <cstring>

extern "C" JNIEXPORT jstring JNICALL
Java_tw_com_huangyi_apkmarket_MainActivity_nativeReadEthernetMac(
        JNIEnv* env, jobject /* thiz */) {
    const int fd = socket(AF_INET, SOCK_DGRAM, 0);
    if (fd < 0) return env->NewStringUTF("");

    struct ifreq request{};
    std::strncpy(request.ifr_name, "eth0", IFNAMSIZ - 1);
    request.ifr_name[IFNAMSIZ - 1] = '\0';
    const int result = ioctl(fd, SIOCGIFHWADDR, &request);
    close(fd);
    if (result != 0) return env->NewStringUTF("");

    const unsigned char* mac =
        reinterpret_cast<const unsigned char*>(request.ifr_hwaddr.sa_data);
    char output[18] = {0};
    std::snprintf(output, sizeof(output), "%02X:%02X:%02X:%02X:%02X:%02X",
                  mac[0], mac[1], mac[2], mac[3], mac[4], mac[5]);
    return env->NewStringUTF(output);
}

// Build marker: ensure CI includes the complete JNI source set.
