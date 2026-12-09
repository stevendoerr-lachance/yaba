# Plain android.bluetooth + org.json; nothing reflective of our own beyond this.
-keepattributes *Annotation*
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Keep domain exception class names readable for simpleName fallbacks in error logs.
-keepnames class dev.steven.s3control.ble.GattException
-keepnames class dev.steven.s3control.ble.BikeRefusedException
-keepnames class dev.steven.s3control.data.ApiException
-keepnames class dev.steven.s3control.data.VaultUnavailableException
