ANDROID_HOME ?= /opt/android-sdk
NDK_HOME ?= $(ANDROID_HOME)/ndk/27.2.12479018
APK_OUT := gnb_android/app/build/outputs/apk/debug/app-debug.apk
DIST_APK := dist/gnb-android-1.6.9-debug.apk

.PHONY: agent-bridge build dist clean

agent-bridge:
	mkdir -p gnb_android/app/src/main/jniLibs/arm64-v8a gnb_android/app/src/main/jniLibs/armeabi-v7a
	cd agent_bridge && CC=$(NDK_HOME)/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang \
		CGO_ENABLED=1 GOOS=android GOARCH=arm64 go build -buildvcs=false -buildmode=c-shared -trimpath -ldflags="-s -w" \
		-o ../gnb_android/app/src/main/jniLibs/arm64-v8a/libmynet_agent.so .
	cd agent_bridge && CC=$(NDK_HOME)/toolchains/llvm/prebuilt/linux-x86_64/bin/armv7a-linux-androideabi26-clang \
		CGO_ENABLED=1 GOOS=android GOARCH=arm GOARM=7 go build -buildvcs=false -buildmode=c-shared -trimpath -ldflags="-s -w" \
		-o ../gnb_android/app/src/main/jniLibs/armeabi-v7a/libmynet_agent.so .
	rm -f gnb_android/app/src/main/jniLibs/*/libmynet_agent.h

build:
	ANDROID_HOME=$(ANDROID_HOME) ANDROID_SDK_ROOT=$(ANDROID_HOME) gradle -p gnb_android assembleDebug
	ls -lh $(APK_OUT)

dist: build
	mkdir -p dist
	cp $(APK_OUT) $(DIST_APK)
	ls -lh $(DIST_APK)

clean:
	ANDROID_HOME=$(ANDROID_HOME) ANDROID_SDK_ROOT=$(ANDROID_HOME) gradle -p gnb_android clean
	rm -rf dist
