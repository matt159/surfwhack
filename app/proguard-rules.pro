# OkHttp / Coil / Media3 ship their own consumer rules.
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
# Jsoup's optional RE2/J regex engine isn't bundled.
-dontwarn com.google.re2j.**
