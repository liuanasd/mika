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
ARGS="${1:-${MIKA_ARGS_FILE:-}}"
if [ -z "$ARGS" ] || [ ! -f "$ARGS" ]; then
  printf '{"ok":false,"error":"bad_args","message":"no argument file; expected MIKA_ARGS_FILE"}\n'
  exit 0
fi

SIZE=$(wc -c < "$ARGS") || exit 1
[ "$SIZE" -le 262144 ] || { printf '{"ok":false,"error":"too_long"}\n'; exit 1; }

# ---------- 极简 JSON：取顶层字符串值 ----------
# json_str <file> <key>：返回已解码的字符串（\\n \\t \\" \\uXXXX 基本覆盖），不存在返回空。
json_str() {
  awk -v key="$2" '
    { buf = buf $0 "\n" }
    END {
      pat = "\"" key "\"[ \t\r\n]*:"
      if (!match(buf, pat)) exit 0
      i = RSTART + RLENGTH
      n = length(buf)
      # 跳过空白
      while (i <= n) { c = substr(buf, i, 1); if (c != " " && c != "\t" && c != "\n" && c != "\r") break; i++ }
      if (substr(buf, i, 1) != "\"") exit 0
      i++
      out = ""
      while (i <= n) {
        c = substr(buf, i, 1)
        if (c == "\\") {
          d = substr(buf, i + 1, 1)
          if (d == "n") out = out "\n"
          else if (d == "t") out = out "\t"
          else if (d == "r") out = out ""
          else if (d == "\"") out = out "\""
          else if (d == "\\") out = out "\\"
          else if (d == "/") out = out "/"
          else if (d == "u") {
            hex = substr(buf, i + 2, 4)
            # 只解 BMP 常用区（中文）；代理对不管，原文里也几乎不会出现
            code = 0
            for (k = 1; k <= 4; k++) {
              ch = substr(hex, k, 1)
              v = index("0123456789abcdef", tolower(ch))
              if (v == 0) { code = 63; break }
              code = code * 16 + (v - 1)
            }
            if (code < 128) out = out sprintf("%c", code)
            else if (code < 2048) out = out sprintf("%c%c", 192 + int(code / 64), 128 + code % 64)
            else out = out sprintf("%c%c%c", 224 + int(code / 4096), 128 + int(code / 64) % 64, 128 + code % 64)
            i = i + 4
          } else out = out d
          i = i + 2
          continue
        }
        if (c == "\"") break
        out = out c
        i++
      }
      # 这里解出来的是真正的文本（换行就是换行），不要再转义；转义统一在输出 JSON 的地方做
      printf "%s", out
    }
  ' "$1"
}

TEXT=$(json_str "$ARGS" text) || exit 1
TARGET=$(json_str "$ARGS" target) || exit 1
CHUNK=$(sed -n 's/.*"chunk"[[:space:]]*:[[:space:]]*"\{0,1\}\([0-9][0-9]*\).*/\1/p' "$ARGS" | head -n 1)
case "$CHUNK" in ?????*) CHUNK=1800 ;; esac
# 目标语言：参数 > 环境变量 MIKA_TRANSLATE_TARGET > 简体中文。
# 目标语言只是分段结果中的标签，不调用翻译服务。
[ -n "$TARGET" ] || TARGET="${MIKA_TRANSLATE_TARGET:-}"
[ -n "$TARGET" ] || TARGET="简体中文"
TARGET_NOTE=""
# 别名匹配时去掉空格和连字符（"Traditional Chinese"、"zh-tw" 都能认），但保留原始值用于透传
NORM=$(printf '%s' "$TARGET" | tr 'A-Z' 'a-z' | tr -d ' _-')
case "$NORM" in
  zh|zhcn|cn|chinese|中文|简体|简体中文|zhhans)
    TARGET="简体中文"; TARGET_NOTE="用中国大陆的习惯用语与标点。" ;;
  zhtw|zhhk|hk|tw|har|hant|繁体|繁體|繁體中文|繁体中文|traditionalchinese)
    TARGET="繁體中文"; TARGET_NOTE="用台灣的習慣用語與標點（軟體、網路、影片這類詞按台灣說法）。" ;;
  ja|jp|japanese|日语|日文|日本語)
    TARGET="日本語"; TARGET_NOTE="自然な日本語で。" ;;
  ko|kr|korean|韩语|韓語|한국어)
    TARGET="한국어"; TARGET_NOTE="자연스러운 한국어로。" ;;
  en|english|英语|英文)
    TARGET="English"; TARGET_NOTE="Natural English." ;;
  *) TARGET_NOTE="" ;;
esac
[ -n "$CHUNK" ] || CHUNK=1800
# 默认 1800；允许调小到 200，上限 6000。
# 小于 200 的不夹到 200，直接回落默认——一段太小只会让切分变碎。
if [ "$CHUNK" -lt 200 ] 2>/dev/null || [ "$CHUNK" -gt 6000 ] 2>/dev/null; then
  CHUNK=1800
fi

if [ -z "$(printf '%s' "$TEXT" | tr -d ' \t\n\r')" ]; then
  printf '{"ok":false,"error":"empty_text","message":"nothing to segment"}\n'
  exit 0
fi

# Keep the existing boundary-aware segmenter. No plaintext work files.
[ "${#TARGET}" -le 128 ] || { printf '{"ok":false,"error":"target_too_long"}\n'; exit 1; }
printf '%s' "$TEXT" | SEG_TARGET="$TARGET" SEG_NOTE="$TARGET_NOTE" awk -v max="$CHUNK" '
  function quote(s, i,c,out) {
    out = "\""
    for (i = 1; i <= length(s); i++) {
      c = substr(s,i,1)
      if (c == "\"" || c == "\\") out = out "\\" c
      else if (c == "\n") out = out "\\n"
      else if (c == "\r") out = out "\\r"
      else if (c == "\t") out = out "\\t"
      else if (c ~ /[[:cntrl:]]/) exit 1
      else out = out c
    }
    return out "\""
  }
  function append_piece(s) {
    if (++n > 40) { print "{\"ok\":false,\"error\":\"too_long\"}"; exit 0 }
    pieces[n] = s
  }
  # awk 的 length/substr 在 Android 的 awk 上按字节算，一个汉字 3 字节；
  # 不按字符切会把半个汉字切成乱码。这里按 UTF-8 前导字节（用字符串比较，避开 ord 的坑）建映射，
  # 长度、截断、取第 k 个字符一律按字符。不是有效 UTF-8 的行退回按字节。
  function buildmap(s,   i, n, c, o, w) {
    split("", CB); split("", CE)
    o = 0; n = length(s)
    for (i = 1; i <= n; i++) {
      c = substr(s, i, 1)
      if (c < "\200") w = 1
      else if (c < "\340") w = 2
      else if (c < "\360") w = 3
      else w = 4
      if (i + w - 1 > n) return 0
      o++; CB[o] = i; CE[o] = i + w - 1
      i += w - 1
    }
    CLEN = o
    return 1
  }
  function charlen(s) { return (buildmap(s)) ? CLEN : length(s) }
  function charsub(s, a, b,   en) {
    if (!buildmap(s)) return substr(s, a, b)
    if (a < 1) a = 1
    if (a > CLEN || b <= 0) return ""
    en = a + b - 1
    if (en > CLEN) en = CLEN
    return substr(s, CB[a], CE[en] - CB[a] + 1)
  }
  function charat(s, k) {
    if (!buildmap(s)) return substr(s, k, 1)
    if (k < 1 || k > CLEN) return ""
    return substr(s, CB[k], CE[k] - CB[k] + 1)
  }
  # 注意：$(...) 会吃掉末尾换行，所以最后一行不追加 \n
  { lines[NR] = $0 }
  END {
    buf = ""; n = 0; pending_blank = ""
    for (r = 1; r <= NR; r++) {
      if (r > 1) pending_blank = pending_blank "\n"
      line = lines[(r)]
      # 空行先记着，等下一行真产出块时再补（否则段落在段尾的空行会丢掉）
      if (line ~ /^[ \t]*$/) continue
      # 先按句末标点切（中英文都认）；长度一律按字符。
      # 循环结束时 rest 为空 = 这一行处理完了；在块里另算 eol 标记，
      # 不另用 cut==0 判行尾（最后一块 cut 也可能 >0，那样就永远不结束）。
      rest = line
      while (1) {
        # 注意：不能写 charlen(rest) + charlen(buf)；buildmap 会改全局 CLEN，先后调用会互相盖掉
        if (!buildmap(rest)) { LEN_REST = length(rest) } else { LEN_REST = CLEN }
        if (!buildmap(buf)) { LEN_BUF = length(buf) } else { LEN_BUF = CLEN }
        eol = 0
        if (LEN_REST + LEN_BUF <= max) {
          piece = rest
          rest = ""
          eol = 1
        } else {
          head = charsub(rest, 1, max)
          buildmap(rest); RLEN = CLEN
          cut = 0
          for (k = charlen(head); k > max * 0.5; k--) {
            ch = charat(head, k)
            if (ch == "." || ch == "!" || ch == "?" || ch == "。" || ch == "！" || ch == "？" || ch == ";" || ch == "；") { cut = k; break }
          }
          if (cut > 0) {
            piece = charsub(rest, 1, cut)
            if (cut >= RLEN) { rest = ""; eol = 1 }
            else { rest = charsub(rest, cut + 1, RLEN - cut) }
          } else {
            piece = head
            if (max >= RLEN) { rest = ""; eol = 1 }
            else { rest = charsub(rest, max + 1, RLEN - max) }
          }
        }
        buf = buf pending_blank piece
        pending_blank = ""
        buildmap(buf); BUF_NOW = CLEN
        if (BUF_NOW >= max) { append_piece(buf); buf = "" }
        if (eol) break
      }
    }
    if (pending_blank != "" && charlen(buf) > 0) buf = buf pending_blank
    if (charlen(buf) > 0) append_piece(buf)
    if (!n) { print "{\"ok\":false,\"error\":\"split_failed\"}"; exit 1 }
    printf "{\"ok\":true,\"mode\":\"segments\",\"target\":%s,\"targetNote\":%s,\"parts\":%d,\"segments\":[", quote(ENVIRON["SEG_TARGET"]), quote(ENVIRON["SEG_NOTE"]), n
    for (i = 1; i <= n; i++)
      printf "%s{\"n\":%d,\"text\":%s}", (i > 1 ? "," : ""), i, quote(pieces[i])
    print "]}"
  }
'
