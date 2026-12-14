#include <jni.h>
#include <stdio.h>
#include <sys/socket.h>
#include <netinet/in.h>
#include <arpa/inet.h>

#ifndef SO_ORIGINAL_DST
#define SO_ORIGINAL_DST 80
#endif

/* Returns "ip:port" of the original destination of a connection redirected by iptables REDIRECT, or null. */
JNIEXPORT jstring JNICALL
Java_com_starsyria_lionproxi_Native_origDst (JNIEnv *env, jclass clazz, jint fd)
{
    struct sockaddr_in addr;
    socklen_t len = sizeof (addr);
    char ip[INET_ADDRSTRLEN];
    char out[64];

    if (getsockopt (fd, IPPROTO_IP, SO_ORIGINAL_DST, &addr, &len) != 0)
        return NULL;
    if (!inet_ntop (AF_INET, &addr.sin_addr, ip, sizeof (ip)))
        return NULL;
    snprintf (out, sizeof (out), "%s:%d", ip, ntohs (addr.sin_port));
    return (*env)->NewStringUTF (env, out);
}
