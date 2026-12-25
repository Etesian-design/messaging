# Smack makes its parsers, its SASL mechanisms and its parts by their names (its own configuration files list them).
-keep class org.jivesoftware.smack.** { *; }
-keep class org.jivesoftware.smackx.** { *; }
# The curve's implementation is chosen by name.
-keep class org.whispersystems.curve25519.** { *; }
# The protobuf runtime reads a message's fields by name.
-keepclassmembers class * extends com.google.protobuf.GeneratedMessageLite { <fields>; }
