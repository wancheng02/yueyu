#!/usr/bin/env bash
# 在任意 Linux x86_64 机器上编 yueyu 的 kernelsu.ko（含 path_hide）。
# 依赖：docker（推荐）或已装 ddk 的 Linux。产物：out/android14-6.1_kernelsu.ko
#
# 用法：
#   bash scripts/build_ko.sh                 # 默认 KMI=android14-6.1
#   KMI=android14-5.15 bash scripts/build_ko.sh
#
# 原理：与仓库自带 .github/workflows/ddk-lkm.yml 完全一致 ——
# 用 ghcr.io/ylarod/ddk-min:<KMI>-<DDK_RELEASE> 容器，在里面跑
# `CONFIG_KSU=m CC=clang make`，然后把 kernelsu.ko 拷出来。
set -euo pipefail

KMI="${KMI:-android14-6.1}"
DDK_RELEASE="${DDK_RELEASE:-20260828}"
IMAGE="ghcr.io/ylarod/ddk-min:${KMI}-${DDK_RELEASE}"
REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT_DIR="${REPO_ROOT}/out"

# 签名口径：必须与 manager 的签名证书一致，否则内核 check_v2_signature 不过，
# 界面会一直显示「未安装」。默认值就是 dist2 里那把 yueyu-release.jks。
PKG="${PKG:-yueyu.kernelsu}"
EXPECTED_SIZE="${EXPECTED_SIZE:-0x0567}"
EXPECTED_HASH="${EXPECTED_HASH:-e4785df157c117a1ed3f9ee5b329b4805c2a609d221e714630922b3b9a1bcd05}"

echo "== KMI=${KMI}  image=${IMAGE}"
echo "== pkg=${PKG} size=${EXPECTED_SIZE} hash=${EXPECTED_HASH}"

mkdir -p "${OUT_DIR}"

if ! command -v docker >/dev/null 2>&1; then
  echo "!! 没有 docker。两条替代路：" >&2
  echo "   1) 装了 Google ddk 的机器上：cd kernel && CONFIG_KSU=m CC=clang make \\" >&2
  echo "        KSU_PACKAGE_NAME=${PKG} KSU_EXPECTED_SIZE=${EXPECTED_SIZE} KSU_EXPECTED_HASH=${EXPECTED_HASH}" >&2
  echo "   2) 直接用 GitHub Actions：push 一个 tag，.github/workflows/release.yml 会出 artifact" >&2
  exit 1
fi

docker run --rm --privileged \
  -v "${REPO_ROOT}":/w -w /w \
  -e KSU_PACKAGE_NAME="${PKG}" \
  -e KSU_EXPECTED_SIZE="${EXPECTED_SIZE}" \
  -e KSU_EXPECTED_HASH="${EXPECTED_HASH}" \
  "${IMAGE}" \
  bash -lc '
    set -euo pipefail
    git config --global --add safe.directory "*"
    cd kernel
    CONFIG_KSU=m CC=clang make \
      KSU_PACKAGE_NAME="$KSU_PACKAGE_NAME" \
      KSU_EXPECTED_SIZE="$KSU_EXPECTED_SIZE" \
      KSU_EXPECTED_HASH="$KSU_EXPECTED_HASH"
    llvm-strip -d kernelsu.ko
    cp kernelsu.ko /w/out/'"${KMI}"'_kernelsu.ko
    ls -l /w/out/'"${KMI}"'_kernelsu.ko
  '

echo "== 产物：${OUT_DIR}/${KMI}_kernelsu.ko"
sha256sum "${OUT_DIR}/${KMI}_kernelsu.ko" || true
