#!/system/bin/sh
# Offline segmentation only. Never accept or relay endpoint credentials.
set -u
if [ -n "${MIKA_TRANSLATE_BASE+x}${MIKA_TRANSLATE_KEY+x}${MIKA_TRANSLATE_MODEL+x}" ]; then
  printf '{"ok":false,"error":"retired_endpoint","message":"请先删除旧翻译端点配置。"}\n'
  exit 1
fi
export LC_ALL=C
for tool in awk sed head tr wc dirname; do
  command -v "$tool" >/dev/null 2>&1 || { printf '{"ok":false,"error":"offline_tools_unavailable"}\n'; exit 1; }
done
FILE="$(dirname "$0")/../docs/translate-languages.md"
[ -f "$FILE" ] || exit 1
printf '{"ok":true,"name":"translate-languages","text":"'
sed -e 's/\\/\\\\/g' -e 's/"/\\"/g' "$FILE" | awk 'BEGIN{first=1} { if (!first) printf "\\n"; first=0; gsub(/\t/, "\\t"); printf "%s", $0 }'
printf '"}\n'
