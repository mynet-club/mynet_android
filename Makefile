ANDROID_HOME ?= /opt/android-sdk
NDK_HOME ?= $(ANDROID_HOME)/ndk/27.2.12479018
READELF := $(NDK_HOME)/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf
ZIPALIGN := $(shell ls -d $(ANDROID_HOME)/build-tools/*/zipalign 2>/dev/null | tail -n 1)
APK_OUT := gnb_android/app/build/outputs/apk/debug/app-debug.apk
DIST_APK := dist/gnb-android-1.7.0-beta-debug.apk
# verify-16k 默认校验调试包；发版时用 APK_TO_CHECK=<release apk> make verify-16k
APK_TO_CHECK ?= $(DIST_APK)
GO_EXTLD := -extldflags "-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384"

.PHONY: agent-bridge build verify-16k dist clean

XFER_DIR ?= $(abspath ../mynet_xfer)
XFER_LIB := $(XFER_DIR)/target/aarch64-linux-android/release
NDK_BIN := $(NDK_HOME)/toolchains/llvm/prebuilt/linux-x86_64/bin
agent-bridge:
	cd $(XFER_DIR) && CC_aarch64_linux_android=$(NDK_BIN)/aarch64-linux-android26-clang AR_aarch64_linux_android=$(NDK_BIN)/llvm-ar cargo build --locked --release --target aarch64-linux-android -p xfer-ffi
	mkdir -p gnb_android/app/src/main/jniLibs/arm64-v8a
	cd agent_bridge && CC=$(NDK_HOME)/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang \
		CGO_LDFLAGS="-L$(XFER_LIB)" CGO_ENABLED=1 GOOS=android GOARCH=arm64 go build -tags mynet_xfer -buildvcs=false -buildmode=c-shared -trimpath -ldflags='-s -w $(GO_EXTLD)' \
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
	@set -eu; tmp=$$(mktemp -d); trap 'rm -r "$$tmp"' EXIT; \
	libs="libgnb.so libmynet_agent.so"; \
	if [ -n "$${MYNET_UTC_ROOT:-}" ] || unzip -Z1 "$(APK_TO_CHECK)" | grep -qx lib/arm64-v8a/libutcd.so; then libs="$$libs libutcd.so"; fi; \
	for so in $$libs; do \
	  echo "  Checking packaged $$so"; \
	  unzip -p "$(APK_TO_CHECK)" "lib/arm64-v8a/$$so" >"$$tmp/$$so"; \
	  $(READELF) -l "$$tmp/$$so" >"$$tmp/headers"; \
	  awk '/^[[:space:]]*LOAD/ { n++; if ($$NF != "0x4000") bad=1 } END { exit (!n || bad) }' "$$tmp/headers"; \
	done; \
	$(READELF) --dyn-syms -W "$$tmp/libmynet_agent.so" >"$$tmp/symbols"; \
	for sym in MynetUTCPrepareV2 MynetUTCTickV2 MynetUTCStopV2 MynetAgentNetworkRebound; do \
	  awk -v name="$$sym" '$$7 != "UND" && $$5 == "GLOBAL" && $$8 == name { found=1 } END { exit !found }' "$$tmp/symbols" || \
	    { echo "Missing Agent export $$sym in APK. Rebuild agent-bridge." >&2; exit 1; }; \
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
