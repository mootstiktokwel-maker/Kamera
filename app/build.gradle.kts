plugins { id("com.android.application"); id("org.jetbrains.kotlin.android"); id("org.jetbrains.kotlin.plugin.compose") }
android { namespace="com.gwix.r30"; compileSdk=36
 defaultConfig { applicationId="com.gwix.r30"; minSdk=24; targetSdk=34; versionCode=1; versionName="1.0" }
 buildFeatures { compose=true }
 compileOptions { sourceCompatibility=JavaVersion.VERSION_17; targetCompatibility=JavaVersion.VERSION_17 }
 kotlinOptions { jvmTarget="17" }
}
dependencies {
 implementation(platform("androidx.compose:compose-bom:2024.12.01"))
 implementation("androidx.core:core-ktx:1.15.0"); implementation("androidx.activity:activity-compose:1.10.0")
 implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7"); implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
 implementation("androidx.compose.animation:animation"); implementation("androidx.compose.ui:ui"); implementation("androidx.compose.ui:ui-tooling-preview"); implementation("androidx.compose.material3:material3"); implementation("androidx.compose.material:material-icons-extended")
 implementation("androidx.camera:camera-core:1.6.2"); implementation("androidx.camera:camera-camera2:1.6.2"); implementation("androidx.camera:camera-lifecycle:1.6.2"); implementation("androidx.camera:camera-view:1.6.2"); implementation("androidx.camera:camera-video:1.6.2"); implementation("androidx.camera:camera-extensions:1.6.2")
 implementation("androidx.exifinterface:exifinterface:1.3.7")
 implementation("com.google.mlkit:segmentation-selfie:16.0.0-beta6")
 implementation("com.google.code.gson:gson:2.11.0"); debugImplementation("androidx.compose.ui:ui-tooling")
}
