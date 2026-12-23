#!/usr/bin/env bash
# ¿Qué necesita el HTTPS de un servidor NetherNet para contestar? Uso: check_tls.sh host puerto [nombre ...]
# Son saludos TLS normales (como los de un cliente), pocos y de uno en uno.
host=$1; port=$2; shift 2
ptr=$(dig +short +time=3 +tries=1 -x "$host" 2>/dev/null | sed 's/\.$//' | head -1)
echo "== DNS inverso de $host: ${ptr:-ninguno}"

try() {
  local label=$1; shift
  echo "== $label"
  timeout 10 openssl s_client -connect "$host:$port" "$@" </dev/null 2>&1 |
    grep -aE "alert|error:|^ *(subject|issuer|depth|verify|[0-9] s:|i:|v:)|Protocol *:|New, TLS|Cipher is|Verif|ALPN|unexpected eof" |
    sort -u | cut -c1-220 | head -14
}

try "TLS 1.3 sin nombre (SNI)" -noservername -tls1_3
try "TLS 1.2 sin nombre (SNI)" -noservername -tls1_2
try "TLS con la IP como nombre" -servername "$host"
try "TLS sin nombre, cualquier cifrado" -noservername -tls1_2 -cipher 'ALL:@SECLEVEL=0'
for name in $ptr "$@"; do try "TLS con nombre $name" -servername "$name"; done
