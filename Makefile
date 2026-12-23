ANDROID_HOME ?= /opt/android-sdk
NDK_HOME ?= $(ANDROID_HOME)/ndk/27.2.12479018
READELF := $(NDK_HOME)/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf
ZIPALIGN := $(shell ls -d $(ANDROID_HOME)/build-tools/*/zipalign 2>/dev/null | tail -n 1)
APK_OUT := gnb_android/app/build/outputs/apk/debug/app-debug.apk
DIST_APK := dist/gnb-android-1.6.9-debug.apk
# verify-16k 默认校验调试包；发版时用 APK_TO_CHECK=<release apk> make verify-16k
APK_TO_CHECK ?= $(DIST_APK)
GO_EXTLD := -extldflags "-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384"

.PHONY: agent-bridge build verify-16k dist clean

agent-bridge:
	mkdir -p gnb_android/app/src/main/jniLibs/arm64-v8a
	cd agent_bridge && CC=$(NDK_HOME)/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang \
		CGO_ENABLED=1 GOOS=android GOARCH=arm64 go build -buildvcs=false -buildmode=c-shared -trimpath -ldflags='-s -w $(GO_EXTLD)' \
		-o ../gnb_android/app/src/main/jniLibs/arm64-v8a/libmynet_agent.so .
	rm -f gnb_android/app/src/main/jniLibs/*/libmynet_agent.h

# ⚠️ 必须依赖 agent-bridge：APK 里打包的是 jniLibs 下的预编译 .so，
# 不先重编桥接库就会把上一次的 libmynet_agent.so 打进包（实测：Kotlin 已是新代码，
# 但 .so 停在旧版 → 运行时 UnsatisfiedLinkError，且 16KB 校验也校验的是旧库）。
build: agent-bridge
	ANDROID_HOME=$(ANDROID_HOME) ANDROID_SDK_ROOT=$(ANDROID_HOME) gradle -p gnb_android assembleDebug
	ls -lh $(APK_OUT)

verify-16k:
	@echo "==> Verifying 16KB ELF LOAD alignment (arm64-v8a)..."
	@for so in gnb_android/app/src/main/jniLibs/arm64-v8a/libmynet_agent.so \
	           gnb_android/app/build/intermediates/stripped_native_libs/debug/stripDebugDebugSymbols/out/lib/arm64-v8a/libgnb.so; do \
	  echo "  Checking $$so"; \
	  bad=$$($(READELF) -l "$$so" | awk '/^[[:space:]]*LOAD/ { if ($$NF != "0x4000") print $$0 }'); \
	  if [ -n "$$bad" ]; then echo "ERROR: $$so has non-16KB LOAD segment:\n$$bad" >&2; exit 1; fi; \
	done
	@echo "==> Verifying APK 16KB zipalign..."
	@$(ZIPALIGN) -c -P 16 4 $(APK_TO_CHECK)
	@echo "✓ 16KB alignment check passed."

dist: build
	mkdir -p dist
	cp $(APK_OUT) $(DIST_APK)
	$(MAKE) verify-16k
	ls -lh $(DIST_APK)

clean:
	ANDROID_HOME=$(ANDROID_HOME) ANDROID_SDK_ROOT=$(ANDROID_HOME) gradle -p gnb_android clean
	rm -rf dist

# Linux host regression with a mock resolver, no Android SDK required.
.PHONY: test-smart-dns
test-smart-dns:
	@mkdir -p gnb_android/app/build/host-tests
	$(CC) -std=gnu11 -Wall -Wextra -Werror -pthread -Ignb_android/app/src/main/cpp \
		tests/smart_dns_test.c gnb_android/app/src/main/cpp/mynet_smart_dns.c \
		-o gnb_android/app/build/host-tests/smart_dns_test
	gnb_android/app/build/host-tests/smart_dns_test
