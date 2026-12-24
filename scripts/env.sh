# Source this file to use the project-local toolchain when no system one is configured.
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]:-$0}")/.." && pwd)"
if [ -x "$ROOT/.toolchain/jdk/bin/java" ]; then
  export JAVA_HOME="$ROOT/.toolchain/jdk"
  export PATH="$JAVA_HOME/bin:$PATH"
fi
if [ -d "$ROOT/.toolchain/sdk/platforms" ]; then
  export ANDROID_HOME="$ROOT/.toolchain/sdk"
  export ANDROID_SDK_ROOT="$ANDROID_HOME"
fi
