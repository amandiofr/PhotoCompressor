# Add project specific ProGuard rules here.
-keepattributes SourceFile,LineNumberTable

# PhotoRepository.exifTags lists these fields by reflection: without this rule R8 removes them
# and every photo loses its date, orientation and location
-keepclassmembers class androidx.exifinterface.media.ExifInterface {
    public static final java.lang.String TAG_*;
}
