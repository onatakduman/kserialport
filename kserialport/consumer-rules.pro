# JNI looks up these native methods by name, so their class and names must
# survive shrinking in the consuming app.
-keepclasseswithmembernames class com.onatakduman.kserialport.SerialPortJNI {
    native <methods>;
}
