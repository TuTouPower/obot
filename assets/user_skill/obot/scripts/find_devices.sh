#!/usr/bin/env bash
# 零依赖发现欧宝设备：mDNS (dns-sd, best-effort) + 同网段 /24 HTTP 探活双通道合并。
# 仅系统自带工具（curl/sed/awk）；有 python3 时仅用于缓存合并。
# 用法: find_devices.sh [--simulate] [--subnet 192.168.1.0/24] [--port 8765] [--timeout-ms 450] [--cache PATH]
set -u

SIMULATE=0
SUBNET=""
PORT=8765
TIMEOUT_MS=450
CACHE="${HOME:-.}/.obot/devices.json"

while [ $# -gt 0 ]; do
  case "$1" in
    --simulate) SIMULATE=1 ;;
    --subnet) SUBNET="${2:-}"; shift ;;
    --port) PORT="${2:-8765}"; shift ;;
    --timeout-ms) TIMEOUT_MS="${2:-450}"; shift ;;
    --cache) CACHE="${2:-}"; shift ;;
    *) echo "unknown arg: $1" >&2; exit 2 ;;
  esac
  shift
done

json_escape() {
  printf '%s' "$1" | sed -e 's/\\/\\\\/g' -e 's/"/\\"/g' -e 's/\t/\\t/g' -e 's/\r//g'
}

json_field_str() {
  # $1=body $2=field -> string value or empty
  printf '%s' "$1" | sed -n "s/.*\"$2\"[[:space:]]*:[[:space:]]*\"\([^\"]*\)\".*/\1/p" | head -n 1
}

json_field_bool() {
  printf '%s' "$1" | sed -n "s/.*\"$2\"[[:space:]]*:[[:space:]]*\(true\|false\).*/\1/p" | head -n 1
}

txt_field() {
  # $1=resolved output $2=TXT key -> value, preserving spaces up to the next known key.
  printf '%s\n' "$1" | tr -d '\r' | awk -v key="$2" '
    BEGIN {
      known = "device_id device_name edition minimal_mode link peripheral port"
      count = split(known, fields, " ")
    }
    {
      token = key "="
      pos = index($0, token)
      if (pos == 0) next
      if (pos > 1 && substr($0, pos - 1, 1) != " ") next
      value = substr($0, pos + length(token))
      cut = 0
      for (i = 1; i <= count; i++) {
        if (fields[i] == key) continue
        next_key = " " fields[i] "="
        at = index(value, next_key)
        if (at > 0 && (cut == 0 || at < cut)) cut = at
      }
      if (cut > 0) value = substr(value, 1, cut - 1)
      sub(/[[:space:]]+$/, "", value)
      print value
      exit
    }
  '
}

emit_device() {
  # $1=body $2=base_url $3=source [$4=board fallback $5=link fallback $6=id fallback $7=name fallback $8=edition fallback]
  local body="${1:-}" base="$2" source="$3"
  [ -n "$body" ] || body="{}"
  local fallback_board="${4:-}" fallback_link="${5:-}"
  local fallback_id="${6:-}" fallback_name="${7:-}" fallback_edition="${8:-standalone}"
  local dev_id dev_name edition busy link board
  dev_id=$(json_field_str "$body" "device_id")
  dev_name=$(json_field_str "$body" "device_name")
  edition=$(json_field_str "$body" "edition")
  busy=$(json_field_bool "$body" "busy")
  link=$(json_field_str "$body" "peripheral_link")
  board=$(json_field_str "$body" "board_name")
  [ -n "$board" ] || board=$(json_field_str "$body" "board_id")
  [ -n "$dev_id" ] || dev_id="$fallback_id"
  [ -n "$dev_name" ] || dev_name="$fallback_name"
  [ -n "$edition" ] || edition="$fallback_edition"
  [ -n "$link" ] || link="$fallback_link"
  [ -n "$link" ] || link="none"
  [ -n "$board" ] || board="$fallback_board"
  printf '{"device_id":"%s","device_name":"%s","base_url":"%s","edition":"%s","busy":%s,"peripheral_link":"%s","board_name":"%s","discovery_source":"%s"}\n' \
    "$(json_escape "$dev_id")" "$(json_escape "$dev_name")" \
    "$(json_escape "$base")" "$(json_escape "$edition")" "${busy:-false}" \
    "$(json_escape "$link")" "$(json_escape "$board")" "$source"
}

TIMEOUT_SEC=$(awk -v ms="$TIMEOUT_MS" 'BEGIN { s = ms / 1000; if (s < 0.2) s = 0.2; printf "%.2f", s }')

probe_ip() {
  # $1=ip/host $2=source $3=outfile [$4=port $5=board fallback $6=link fallback $7=id fallback $8=name fallback $9=edition fallback]
  local ip="$1" source="$2" out="$3" port="${4:-$PORT}"
  local body=""
  body=$(curl -s -m "$TIMEOUT_SEC" "http://$ip:$port/v1/health" 2>/dev/null) || body=""
  case "$body" in
    *'"obot-open-api"'*)
      emit_device "$body" "http://$ip:$port" "$source" "${5:-}" "${6:-}" "${7:-}" "${8:-}" "${9:-}" >> "$out"
      return 0
      ;;
  esac
  # mDNS TXT already carries identity/link/board facts; keep the hit even when
  # the health probe is temporarily unreachable or behind a non-default port.
  if [ "$source" = "mdns" ] && { [ -n "${7:-}" ] || [ -n "${8:-}" ]; }; then
    emit_device "{}" "http://$ip:$port" "$source" "${5:-}" "${6:-}" "${7:-}" "${8:-}" "${9:-}" >> "$out"
  fi
}

detect_subnet() {
  if [ -n "$SUBNET" ]; then
    printf '%s\n' "$SUBNET"
    return
  fi
  local ip="" iface=""
  if command -v route >/dev/null 2>&1; then
    iface=$(route -n get default 2>/dev/null | awk '/^[[:space:]]*interface:/{print $2; exit}')
    if [ -n "$iface" ]; then
      ip=$(ifconfig "$iface" 2>/dev/null | awk '/inet /{print $2; exit}')
    fi
    if [ -z "$ip" ]; then
      ip=$(route -n get default 2>/dev/null | awk '/^[[:space:]]*ifaddr:/{print $2; exit}')
    fi
  fi
  if [ -z "$ip" ]; then
    ip=$(ip -4 route get 1.1.1.1 2>/dev/null | awk '{for (i = 1; i <= NF; i++) if ($i == "src") {print $(i + 1); exit}}')
  fi
  if [ -z "$ip" ]; then
    ip=$(ifconfig 2>/dev/null | awk '/inet / && $2 !~ /^127\./ {print $2; exit}')
  fi
  if [ -z "$ip" ]; then
    ip=$(ip -4 addr show scope global 2>/dev/null | awk '/inet /{split($2,a,"/"); print a[1]; exit}')
  fi
  case "$ip" in
    [!0-9]*|"") printf '192.168.1.0/24\n' ;;
    *) printf '%s\n' "$(printf '%s' "$ip" | cut -d. -f1-3).0/24" ;;
  esac
}

mdns_entries() {
  # best-effort: dns-sd -B instance names (spaces preserved) + dns-sd -L target/port/TXT.
  # One line per hit: ip|port|device_id|device_name|edition|link|peripheral|instance
  command -v dns-sd >/dev/null 2>&1 || return 0
  local tmp="${TMPDIR:-/tmp}/obot_mdns_names.$$"
  rm -f "$tmp"
  dns-sd -B _obot._tcp local. > "$tmp" 2>/dev/null &
  local bgpid=$!
  sleep 2
  kill "$bgpid" 2>/dev/null || true
  wait "$bgpid" 2>/dev/null || true
  [ -f "$tmp" ] || return 0
  local names_file="${TMPDIR:-/tmp}/obot_mdns_instances.$$"
  # dns-sd timeline columns: timestamp A/R flags if domain service_type instance...
  # Instance names may contain spaces, so everything after the service-type token is the name.
  awk '{
    svc = 0
    for (i = 1; i <= NF; i++) {
      if ($i ~ /^_obot\._tcp\.?$/) { svc = i; break }
    }
    if (svc == 0 || svc >= NF) next
    name = ""
    for (i = svc + 1; i <= NF; i++) name = name (i > svc + 1 ? " " : "") $i
    if (name != "") print name
  }' "$tmp" 2>/dev/null | sort -u > "$names_file"
  rm -f "$tmp"
  local resolved_count=0
  while IFS= read -r name || [ -n "$name" ]; do
    [ "$resolved_count" -ge 25 ] && break
    resolved_count=$((resolved_count + 1))
    local resolve_tmp="${TMPDIR:-/tmp}/obot_mdns_resolve.$$"
    rm -f "$resolve_tmp"
    dns-sd -L "$name" _obot._tcp local. > "$resolve_tmp" 2>/dev/null &
    local rp=$!
    sleep 2
    kill "$rp" 2>/dev/null || true
    wait "$rp" 2>/dev/null || true
    local resolved endpoint host port txt_port ip
    resolved=$(cat "$resolve_tmp" 2>/dev/null)
    rm -f "$resolve_tmp"
    [ -n "$resolved" ] || continue

    endpoint=$(printf '%s\n' "$resolved" | tr -d '\r' \
      | sed -n 's/.*can be reached at[[:space:]]*\([^[:space:]]*\).*/\1/p' | head -n 1)
    host=""
    port=""
    if [ -n "$endpoint" ]; then
      host="${endpoint%:*}"
      port="${endpoint##*:}"
      if [ "$host" = "$endpoint" ]; then port=""; fi
    fi
    host="${host%.}"
    txt_port=$(txt_field "$resolved" port)
    case "$txt_port" in
      ''|*[!0-9]*) ;;
      *)
        if [ "$txt_port" -ge 1 ] && [ "$txt_port" -le 65535 ]; then
          port="$txt_port"
        fi
        ;;
    esac
    case "$port" in
      ''|*[!0-9]*) port="$PORT" ;;
      *)
        if [ "$port" -lt 1 ] || [ "$port" -gt 65535 ]; then
          port="$PORT"
        fi
        ;;
    esac
    [ -n "$host" ] || continue

    ip=""
    case "$host" in
      [0-9]*.[0-9]*.[0-9]*.[0-9]*) ip="$host" ;;
    esac
    if [ -z "$ip" ] && command -v dscacheutil >/dev/null 2>&1; then
      ip=$(dscacheutil -q host -a name "$host" 2>/dev/null | awk '/ip_address/{print $2; exit}')
      if [ -z "$ip" ]; then
        ip=$(dscacheutil -q host -a name "$host." 2>/dev/null | awk '/ip_address/{print $2; exit}')
      fi
    fi
    if [ -z "$ip" ] && command -v getent >/dev/null 2>&1; then
      ip=$(getent hosts "$host" 2>/dev/null | awk '{print $1; exit}')
    fi
    [ -n "$ip" ] || ip="$host"

    local device_id device_name edition link peripheral
    device_id=$(txt_field "$resolved" device_id)
    device_name=$(txt_field "$resolved" device_name)
    edition=$(txt_field "$resolved" edition)
    link=$(txt_field "$resolved" link)
    peripheral=$(txt_field "$resolved" peripheral)
    [ -n "$device_name" ] || device_name="$name"
    [ -n "$edition" ] || edition="standalone"
    [ -n "$link" ] || link="none"
    [ -n "$peripheral" ] || peripheral="none"
    printf '%s|%s|%s|%s|%s|%s|%s|%s\n' \
      "$ip" "$port" "$device_id" "$device_name" "$edition" "$link" "$peripheral" "$name"
  done < "$names_file"
  rm -f "$names_file"
}

merge_results() {
  # $1=mdns_jsonl $2=probe_jsonl -> merged JSON array on stdout (dedupe by device_id/base_url, source merge rule).
  awk '
    function getid(line,    id) {
      if (match(line, /"device_id":"[^"]*"/)) {
        id = substr(line, RSTART + 13, RLENGTH - 14)
        if (id != "") return id
      }
      if (match(line, /"base_url":"[^"]*"/)) return substr(line, RSTART + 12, RLENGTH - 13)
      return line
    }
    function strval(line, key,    pat) {
      pat = "\"" key "\":\"[^\"]*\""
      if (match(line, pat)) return substr(line, RSTART + length(key) + 4, RLENGTH - length(key) - 5)
      return ""
    }
    function fill_from(old, cur, key,    curval, oldval, token, pos) {
      curval = strval(cur, key)
      if (curval != "" && curval != "none") return cur
      oldval = strval(old, key)
      if (oldval == "" || oldval == "none") return cur
      token = "\"" key "\":\"" curval "\""
      pos = index(cur, token)
      if (pos == 0) return cur
      return substr(cur, 1, pos - 1) "\"" key "\":\"" oldval "\"" substr(cur, pos + length(token))
    }
    {
      id = getid($0)
      this_src = (FILENAME == ARGV[1]) ? "mdns" : "probe"
      if (id in seen) {
        if (seen_src[id] != this_src) {
          merged = $0
          old = out[id]
          split("device_id device_name base_url edition peripheral_link board_name", keys, " ")
          for (k = 1; k <= 6; k++) merged = fill_from(old, merged, keys[k])
          gsub(/"discovery_source":"[^"]*"/, "\"discovery_source\":\"mdns+probe\"", merged)
          out[id] = merged
          seen_src[id] = "mdns+probe"
        }
      } else {
        seen[id] = 1
        seen_src[id] = this_src
        out[id] = $0
        order[++count] = id
      }
    }
    END {
      printf "["
      for (i = 1; i <= count; i++) {
        if (i > 1) printf ","
        printf "\n%s", out[order[i]]
      }
      if (count > 0) printf "\n"
      printf "]\n"
    }
  ' "$1" "$2"
}

if [ "$SIMULATE" = "1" ]; then
  cat <<'JSON'
[
  {"device_id":"sample-device-001","device_name":"MEIZU20-0001","base_url":"http://192.168.1.101:8765","edition":"standalone","busy":false,"peripheral_link":"ble_gatt","board_name":"obot-l6cLxTXx","discovery_source":"simulate"},
  {"device_id":"sample-device-002","device_name":"MEIZU20-0002","base_url":"http://192.168.1.102:8765","edition":"standalone","busy":true,"peripheral_link":"usb_cdc","board_name":"obot-005B1250","discovery_source":"simulate"}
]
JSON
  exit 0
fi

WORKDIR=$(mktemp -d "${TMPDIR:-/tmp}/obot_find.XXXXXX")
trap 'rm -rf "$WORKDIR"' EXIT
MDNS_OUT="$WORKDIR/mdns.jsonl"
PROBE_OUT="$WORKDIR/probe.jsonl"
: > "$MDNS_OUT"
: > "$PROBE_OUT"

# mDNS 通道（best-effort）：解析实例名/主机/端口/TXT，再优先按真实服务端口探活；
# 探活暂不可达时保留 TXT 中的身份、链路与板号，交给合并阶段与探活结果互补。
MDNS_LINES="$WORKDIR/mdns.tsv"
mdns_entries > "$MDNS_LINES"
while IFS='|' read -r mdns_ip mdns_port mdns_id mdns_name mdns_edition mdns_link mdns_peripheral mdns_instance; do
  [ -n "$mdns_ip" ] || continue
  [ -n "$mdns_name" ] || mdns_name="$mdns_instance"
  [ -n "$mdns_edition" ] || mdns_edition="standalone"
  [ -n "$mdns_link" ] || mdns_link="none"
  mdns_board="$mdns_peripheral"
  [ "$mdns_board" = "none" ] && mdns_board=""
  probe_ip "$mdns_ip" "mdns" "$MDNS_OUT" "$mdns_port" "$mdns_board" "$mdns_link"     "$mdns_id" "$mdns_name" "$mdns_edition"
done < "$MDNS_LINES"

# /24 HTTP 探活通道（并发）
NET8=$(detect_subnet | awk -F/ '{print $1}' | cut -d. -f1-3)
i=1
while [ "$i" -le 254 ]; do
  probe_ip "$NET8.$i" "probe" "$PROBE_OUT" &
  i=$((i + 1))
done
wait

MERGED=$(merge_results "$MDNS_OUT" "$PROBE_OUT")

# 本地缓存合并：有 python3 时按 device_id 合并旧缓存，无则以本次结果覆盖写入。
mkdir -p "$(dirname "$CACHE")"
if command -v python3 >/dev/null 2>&1 && [ -f "$CACHE" ]; then
  printf '%s' "$MERGED" > "$WORKDIR/current.json"
  python3 - "$CACHE" "$WORKDIR/current.json" <<'PYEOF'
import json, sys
cache_path, current_path = sys.argv[1], sys.argv[2]
merged = {}
try:
    for entry in json.load(open(cache_path, encoding="utf-8")):
        if isinstance(entry, dict):
            merged[entry.get("device_id") or entry.get("base_url") or ""] = entry
except Exception:
    pass
for entry in json.load(open(current_path, encoding="utf-8")):
    merged[entry.get("device_id") or entry.get("base_url") or ""] = entry
with open(cache_path, "w", encoding="utf-8") as fh:
    json.dump([merged[k] for k in sorted(merged)], fh, ensure_ascii=False, indent=2)
PYEOF
else
  printf '%s\n' "$MERGED" > "$CACHE"
fi

printf '%s\n' "$MERGED"
