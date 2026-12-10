ANDROID_HOME ?= /opt/android-sdk
GRADLE ?= gradle
APP_DIR := gnb_android
APK_DEBUG := $(APP_DIR)/app/build/outputs/apk/debug/app-debug.apk
APK_RELEASE := $(APP_DIR)/app/build/outputs/apk/release/app-release-unsigned.apk

.PHONY: debug release clean dist

debug:
	ANDROID_HOME=$(ANDROID_HOME) ANDROID_SDK_ROOT=$(ANDROID_HOME) $(GRADLE) -p $(APP_DIR) assembleDebug
	@ls -lh $(APK_DEBUG)

release:
	ANDROID_HOME=$(ANDROID_HOME) ANDROID_SDK_ROOT=$(ANDROID_HOME) $(GRADLE) -p $(APP_DIR) assembleRelease
	@ls -lh $(APK_RELEASE)

dist: debug
	mkdir -p dist
	cp $(APK_DEBUG) dist/gnb-android-1.6.9-debug.apk
	@ls -lh dist/gnb-android-1.6.9-debug.apk

clean:
	ANDROID_HOME=$(ANDROID_HOME) ANDROID_SDK_ROOT=$(ANDROID_HOME) $(GRADLE) -p $(APP_DIR) clean
	rm -rf dist
