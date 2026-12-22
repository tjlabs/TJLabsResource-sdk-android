# Resource SDK 3.0 — 호스트 앱이 minify 할 때 적용되는 규칙.
# 모듈 사이에서 주고받는 타입은 난독화하지 않는다 (Auth platform.md 보안, A-07).
-keep class com.tjlabs.tjlabsresource_sdk_android.** { *; }
-keep interface com.tjlabs.tjlabsresource_sdk_android.** { *; }
