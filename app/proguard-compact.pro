# שמירת מידע בסיסי לדיבאג/חריגות, אנוטציות וגנריקה
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,SourceFile,LineNumberTable

# שמירת מתודות Native (JNI) עבור MapLibre ו־SQLite
-keepclasseswithmembers class * {
    native <methods>;
}

# שמירת מחלקות MapLibre, GeoJSON ו-Gson כדי שמפת האופליין ושכבות התחנות יעבדו תקין
-keep class org.maplibre.** { *; }
-keep class com.google.gson.** { *; }

# שמירת מחלקות GraphHopper 8.0 והתלויות החיוניות שלו (פרופילים, תרגומים וגרף הליכה)
-keep class com.graphhopper.** { *; }
-keep class com.fasterxml.jackson.** { *; }
-keep class org.locationtech.jts.** { *; }
-keep class com.carrotsearch.hppc.** { *; }
-keep class org.slf4j.** { *; }

# שמירת אובייקטים סדרתיים באנדרואיד
-keepclassmembers class * implements java.io.Serializable { *; }
-keepclassmembers class * implements android.os.Parcelable {
    public static final ** CREATOR;
}

# השתקת אזהרות R8 עבור ספריות Java שולחניות ש-GraphHopper / OkHttp מפנים אליהן
-dontwarn com.graphhopper.**
-dontwarn com.fasterxml.jackson.**
-dontwarn org.locationtech.jts.**
-dontwarn com.carrotsearch.hppc.**
-dontwarn org.slf4j.**
-dontwarn org.codehaus.janino.**
-dontwarn org.codehaus.commons.**
-dontwarn java.beans.**
-dontwarn java.awt.**
-dontwarn java.lang.management.**
-dontwarn javax.annotation.**
-dontwarn javax.imageio.**
-dontwarn javax.management.**
-dontwarn javax.naming.**
-dontwarn javax.xml.**
-dontwarn org.w3c.dom.**
-dontwarn org.xml.sax.**
-dontwarn sun.misc.**
-dontwarn com.google.errorprone.annotations.**
-dontwarn org.maplibre.**
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn kotlinx.coroutines.**
-dontwarn kotlin.**
-dontwarn aQute.bnd.annotation.**
-dontwarn com.ctc.wstx.**
-dontwarn org.codehaus.stax2.**
