# Keep Paho MQTT callbacks and reflection targets if minify is ever enabled
-keep class org.eclipse.paho.client.mqttv3.** { *; }
-dontwarn org.eclipse.paho.client.mqttv3.**
