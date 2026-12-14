#!/usr/bin/env python3
"""Make hev-socks5-tunnel bind its JNI methods by symbol name instead of FindClass/RegisterNatives in JNI_OnLoad.

On recent Android versions FindClass inside JNI_OnLoad can fail with NoClassDefFoundError for app classes,
which breaks System.loadLibrary(). Exporting Java_hev_htproxy_TProxyService_* symbols avoids FindClass entirely.
"""
import re
import sys

path = sys.argv[1]
src = open(path, encoding="utf-8").read()
assert "static jboolean\nnative_start_service" in src, "unexpected hev-socks5-tunnel JNI layout (pin the commit)"

pattern = re.compile(
    r"klass = \(\*env\)->FindClass.*?DeleteLocalRef \(env, klass\);(?:\s*if \(res < 0\)\s*return JNI_ERR;)?",
    re.S,
)
new_src, n = pattern.subn("(void)klass; /* Lion Proxi: natives are bound by symbol name below */", src, count=1)
assert n == 1, "JNI_OnLoad block not found - hev-socks5-tunnel layout changed"

exports = r'''
/* ---- Lion Proxi patch: bind by symbol name (no FindClass / RegisterNatives) ---- */
JNIEXPORT jboolean JNICALL
Java_hev_htproxy_TProxyService_TProxyStartService (JNIEnv *env, jclass clazz,
                                                   jstring config_path, jint fd)
{
    return native_start_service (env, NULL, config_path, fd);
}

JNIEXPORT jboolean JNICALL
Java_hev_htproxy_TProxyService_TProxyStopService (JNIEnv *env, jclass clazz)
{
    return native_stop_service (env, NULL);
}

JNIEXPORT jboolean JNICALL
Java_hev_htproxy_TProxyService_TProxyIsRunning (JNIEnv *env, jclass clazz)
{
    return native_is_running (env, NULL);
}

JNIEXPORT jlongArray JNICALL
Java_hev_htproxy_TProxyService_TProxyGetStats (JNIEnv *env, jclass clazz)
{
    return native_get_stats (env, NULL);
}

'''
idx = new_src.rfind("#endif /* ANDROID */")
assert idx != -1, "ANDROID endif marker not found"
new_src = new_src[:idx] + exports + new_src[idx:]
open(path, "w", encoding="utf-8").write(new_src)
print("hev-jni.c patched OK")
