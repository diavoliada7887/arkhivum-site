#!/usr/bin/env bash
# Build the embedded runtime with Android libc, not a Linux or Termux binary.
set -euo pipefail
hvati="$(cd "$(dirname "$0")/.." && pwd)"
ndk="${1:?pass the Android NDK directory}"
output="${2:-$hvati/app/build/hvati-runtime}"
revision=d7215b0ad3fc2c562e8317fd9bca058fd4863804
digest=a49defe70cbcae9226d9fac025af116e87ebae2440dcff1ca3c80b79e1cdef0b
work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT
curl -fsSL --retry 3 "https://codeload.github.com/quickjs-ng/quickjs/tar.gz/$revision" -o "$work/source.tar.gz"
echo "$digest  $work/source.tar.gz" | sha256sum --check
mkdir "$work/src"
tar -xzf "$work/source.tar.gz" --strip-components=1 -C "$work/src"
# A detached JavaScript process must not outlive the isolated Python engine.
python3 - "$work/src/qjs.c" <<'PY'
from pathlib import Path
import sys
p = Path(sys.argv[1])
s = p.read_text()
main = "int main(int argc, char **argv)\n{"
assert s.count(main) == 1
s = s.replace(main, main + """
#ifdef __ANDROID__
    pid_t parent = getppid();
    if (parent <= 1 || prctl(PR_SET_PDEATHSIG, SIGKILL) < 0 || getppid() != parent)
        return 125;
#endif
""")
p.write_text("#ifdef __ANDROID__\n#include <signal.h>\n#include <sys/prctl.h>\n#include <unistd.h>\n#endif\n" + s)
PY
cmake -S "$work/src" -B "$work/build" -G Ninja \
  -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-29 -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON \
  -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=OFF -DQJS_ENABLE_INSTALL=OFF \
  '-DCMAKE_EXE_LINKER_FLAGS=-Wl,-z,max-page-size=16384'
cmake --build "$work/build" --target qjs_exe --parallel 2
mkdir -p "$output/jniLibs/arm64-v8a" "$output/assets"
install -m 755 "$work/build/qjs" "$output/jniLibs/arm64-v8a/libhvati-qjs.so"
install -m 644 "$work/src/LICENSE" "$output/assets/Hvati-QuickJS-NG-LICENSE.txt"
