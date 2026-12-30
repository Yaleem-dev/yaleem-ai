# Yaleem keeps release builds unminified for now; these rules are here so a future
# minifyEnabled=true does not strip the pieces the system binds to by name.

# Services & receivers instantiated by the framework
-keep class com.yaleem.ai.service.** { *; }
-keep class com.yaleem.ai.YaleemApp { *; }

# org.json is part of the platform — nothing to keep, but the casts must survive.
-keepclassmembers class org.json.** { *; }
