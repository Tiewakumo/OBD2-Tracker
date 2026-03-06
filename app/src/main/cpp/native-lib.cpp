#include <jni.h>
#include <sstream>
#include <iomanip>
#include <string>

extern "C"
JNIEXPORT jstring JNICALL
Java_com_example_gpsonly_MainActivity_formatLocationNative(
        JNIEnv* env,
        jobject /* this */,
        jdouble lat,
        jdouble lon,
        jfloat acc,
        jlong timeMs) {

    std::ostringstream ss;
    ss << std::fixed << std::setprecision(6);
    ss << "C++ formatted:\n";
    ss << "LAT: " << lat << "\n";
    ss << "LON: " << lon << "\n";
    ss << "ACC: " << acc << " m\n";
    ss << "TIME(ms): " << timeMs;

    std::string out = ss.str();
    return env->NewStringUTF(out.c_str());
}
