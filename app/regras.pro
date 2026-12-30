# chamado pelo codigo nativo
-keep class ai.onnxruntime.** { *; }
-keep class org.opencv.core.** { *; }
-keepclassmembers class org.opencv.** { native <methods>; }
-dontwarn org.opencv.**
