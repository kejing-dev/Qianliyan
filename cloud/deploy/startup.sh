#!/bin/bash
# 千里眼 Qianliyan cloud — first-boot / every-boot setup for one Debian 13 VM on Google Compute Engine.
# Give this file to the VM as its `startup-script` metadata. It is safe to run again (reboot, or by hand:
#   sudo google_metadata_script_runner startup).
#
# What ends up running on the VM:
#   haproxy  :443       splits TLS by server name — turn.<host> -> coturn :5349, everything else -> Caddy :8443
#   caddy    :80 :8443  https for the expert page + wss /signal (Let's Encrypt certificates, renewed by Caddy)
#   node     :8787      cloud/server.js (pairing + signalling), loopback only
#   coturn   :3478 udp+tcp, :5349 tls   the TURN relay (media goes through it only when a direct path fails)
#
# Why 443 for TURN too: hotel, factory and guest networks often let only tcp/443 out. A relay reachable on
# 443 with real TLS is what keeps a call possible there.
#
# Metadata keys read (all optional):
#   qly-host    public host name, e.g. qly.example.com. Default: <external-ip-with-dashes>.sslip.io
#   qly-ref     git branch or tag of the repository to run. Default: main
#   qly-repo    repository URL. Default: https://github.com/kejing-dev/Qianliyan.git
#   qly-host-keys  comma list of keys a headset must present to open a room (the app gets one at build time,
#                  -Pqly.cloudKey). Default: one key is generated here on first boot; read it on the VM with
#                  `sudo grep HOST_KEYS /etc/qianliyan/cloud.env`. Set `open` to run without keys (tests only:
#                  anyone who finds the server could then open rooms and use the relay within the quotas).
# Secrets: the TURN secret is generated here on first boot and stays in /etc/qianliyan/cloud.env (root, 0600).
set -euo pipefail
exec > >(tee -a /var/log/qianliyan-startup.log) 2>&1
echo "== qianliyan startup $(date -Is)"

md() { curl -sf -H 'Metadata-Flavor: Google' "http://metadata.google.internal/computeMetadata/v1/$1" || true; }
EXT_IP="$(md instance/network-interfaces/0/access-configs/0/external-ip)"
INT_IP="$(md instance/network-interfaces/0/ip)"
HOST="$(md instance/attributes/qly-host)"
REF="$(md instance/attributes/qly-ref)"
REPO="$(md instance/attributes/qly-repo)"
HOST_KEYS="$(md instance/attributes/qly-host-keys)"
[ -n "$EXT_IP" ] || { echo "no external IP on this VM"; exit 1; }
[ -n "$HOST" ] || HOST="${EXT_IP//./-}.sslip.io"
[ -n "$REF" ] || REF=main
[ -n "$REPO" ] || REPO=https://github.com/kejing-dev/Qianliyan.git
TURN_HOST="turn.$HOST"
echo "host=$HOST turn=$TURN_HOST ext=$EXT_IP int=$INT_IP ref=$REF"

# ---- packages
export DEBIAN_FRONTEND=noninteractive
if ! command -v caddy >/dev/null || ! command -v turnserver >/dev/null || ! command -v haproxy >/dev/null || ! command -v node >/dev/null; then
  apt-get update -q
  apt-get install -y -q --no-install-recommends coturn haproxy nodejs npm git ca-certificates openssl curl gnupg debian-keyring debian-archive-keyring apt-transport-https
  # Caddy from its own repository: the PROXY-protocol listener (needed behind haproxy to keep client addresses) came in 2.7,
  # Debian 13 ships 2.6
  if [ ! -f /usr/share/keyrings/caddy-stable-archive-keyring.gpg ]; then
    curl -1sLf 'https://dl.cloudsmith.io/public/caddy/stable/gpg.key' | gpg --dearmor -o /usr/share/keyrings/caddy-stable-archive-keyring.gpg
    curl -1sLf 'https://dl.cloudsmith.io/public/caddy/stable/debian.deb.txt' > /etc/apt/sources.list.d/caddy-stable.list
    chmod o+r /usr/share/keyrings/caddy-stable-archive-keyring.gpg /etc/apt/sources.list.d/caddy-stable.list
    apt-get update -q
  fi
  apt-get install -y -q caddy
fi

# ---- the app
id qianliyan >/dev/null 2>&1 || useradd --system --home /opt/qianliyan --shell /usr/sbin/nologin qianliyan
mkdir -p /opt/qianliyan /etc/qianliyan
if [ -d /opt/qianliyan/src/.git ]; then
  git -C /opt/qianliyan/src fetch -q --depth 1 origin "$REF" && git -C /opt/qianliyan/src checkout -q -f FETCH_HEAD
else
  git clone -q --depth 1 --branch "$REF" "$REPO" /opt/qianliyan/src
fi
(cd /opt/qianliyan/src/cloud && npm ci --omit=dev --no-audit --no-fund -q)
chown -R qianliyan:qianliyan /opt/qianliyan

# ---- secrets + environment (kept across boots)
ENV=/etc/qianliyan/cloud.env
if [ ! -f "$ENV" ]; then
  umask 077
  { echo "TURN_SECRET=$(openssl rand -hex 32)"; echo "HOST_KEYS=$(openssl rand -hex 16)"; } > "$ENV"
fi
TURN_SECRET="$(grep '^TURN_SECRET=' "$ENV" | cut -d= -f2)"
case "$HOST_KEYS" in
  open) HOST_KEYS="" ;;
  "") HOST_KEYS="$(grep '^HOST_KEYS=' "$ENV" | cut -d= -f2)" ;;
esac
umask 077
cat > "$ENV" <<EOF
TURN_SECRET=$TURN_SECRET
PORT=8787
BIND=127.0.0.1
TRUST_PROXY=1
TURN_HOST=$TURN_HOST
TURN_PORT=3478
TURN_TLS_PORT=443
TURN_TTL_S=14400
STUN_URLS=stun:$TURN_HOST:3478
HOST_KEYS=$HOST_KEYS
EXPERT_PAGE=/opt/qianliyan/src/app/src/main/assets/expert.html
EOF
chmod 600 "$ENV"
umask 022

cat > /etc/systemd/system/qianliyan-cloud.service <<'EOF'
[Unit]
Description=Qianliyan cloud (pairing + signalling)
After=network-online.target
Wants=network-online.target

[Service]
User=qianliyan
WorkingDirectory=/opt/qianliyan/src/cloud
EnvironmentFile=/etc/qianliyan/cloud.env
ExecStart=/usr/bin/node server.js
Restart=always
RestartSec=2
NoNewPrivileges=true
ProtectSystem=strict
ProtectHome=true
PrivateTmp=true

[Install]
WantedBy=multi-user.target
EOF

# ---- caddy: https on 8443 behind haproxy; port 80 answers the certificate challenges and redirects
cat > /etc/caddy/Caddyfile <<EOF
{
	https_port 8443
	servers :8443 {
		listener_wrappers {
			proxy_protocol {
				allow 127.0.0.1/32
			}
			tls
		}
	}
}
$HOST {
	encode gzip
	reverse_proxy 127.0.0.1:8787
}
# no site here: this name only needs a certificate, which coturn uses for TURN over TLS
$TURN_HOST {
	respond "turn" 200
}
EOF

# ---- haproxy: one public 443, split by TLS server name
cat > /etc/haproxy/haproxy.cfg <<EOF
global
	log /dev/log local0
	maxconn 4096
	user haproxy
	group haproxy
	daemon
defaults
	log global
	mode tcp
	option dontlognull
	timeout connect 5s
	timeout client 1h
	timeout server 1h
frontend tls443
	bind :443
	tcp-request inspect-delay 5s
	tcp-request content accept if { req_ssl_hello_type 1 }
	use_backend turn if { req_ssl_sni -i $TURN_HOST }
	default_backend web
backend web
	server caddy 127.0.0.1:8443 send-proxy-v2
backend turn
	server coturn 127.0.0.1:5349
EOF

# ---- coturn
install -d -o turnserver -g turnserver -m 750 /etc/coturn-certs
cat > /etc/turnserver.conf <<EOF
listening-port=3478
tls-listening-port=5349
listening-ip=0.0.0.0
relay-ip=$INT_IP
external-ip=$EXT_IP/$INT_IP
min-port=49160
max-port=49400
fingerprint
use-auth-secret
static-auth-secret=$TURN_SECRET
realm=$TURN_HOST
server-name=$TURN_HOST
cert=/etc/coturn-certs/turn.crt
pkey=/etc/coturn-certs/turn.key
no-tlsv1
no-tlsv1_1
no-cli
no-multicast-peers
stale-nonce=600
total-quota=60
user-quota=12
# bytes per second for one relayed session (4 Mbit/s): a call needs under 3, a stolen credential cannot do much more
max-bps=500000
# the relay must never be a way into private networks or the cloud metadata service (loopback is refused by default)
denied-peer-ip=0.0.0.0-0.255.255.255
denied-peer-ip=10.0.0.0-10.255.255.255
denied-peer-ip=100.64.0.0-100.127.255.255
denied-peer-ip=127.0.0.0-127.255.255.255
denied-peer-ip=169.254.0.0-169.254.255.255
denied-peer-ip=172.16.0.0-172.31.255.255
denied-peer-ip=192.168.0.0-192.168.255.255
# both ends of a call may be relayed here: their relay addresses are this VM's own
allowed-peer-ip=$INT_IP
syslog
EOF
chmod 640 /etc/turnserver.conf; chown root:turnserver /etc/turnserver.conf
grep -q '^TURNSERVER_ENABLED=1' /etc/default/coturn 2>/dev/null || echo 'TURNSERVER_ENABLED=1' >> /etc/default/coturn

# copies the certificate Caddy obtained for the TURN name to where coturn may read it; restarts coturn when it changed
cat > /usr/local/sbin/qianliyan-turn-cert <<EOF
#!/bin/bash
set -euo pipefail
src=\$(find /var/lib/caddy/.local/share/caddy/certificates -type d -name '$TURN_HOST' 2>/dev/null | head -1)
[ -n "\$src" ] && [ -s "\$src/$TURN_HOST.crt" ] || { echo "no certificate for $TURN_HOST yet"; exit 0; }
if ! cmp -s "\$src/$TURN_HOST.crt" /etc/coturn-certs/turn.crt; then
  install -o turnserver -g turnserver -m 640 "\$src/$TURN_HOST.crt" /etc/coturn-certs/turn.crt
  install -o turnserver -g turnserver -m 640 "\$src/$TURN_HOST.key" /etc/coturn-certs/turn.key
  systemctl restart coturn
  echo "TURN certificate installed"
fi
EOF
chmod 755 /usr/local/sbin/qianliyan-turn-cert
cat > /etc/systemd/system/qianliyan-turn-cert.service <<'EOF'
[Unit]
Description=Copy the TURN certificate from Caddy to coturn
[Service]
Type=oneshot
ExecStart=/usr/local/sbin/qianliyan-turn-cert
EOF
cat > /etc/systemd/system/qianliyan-turn-cert.timer <<'EOF'
[Unit]
Description=Check the TURN certificate
[Timer]
OnBootSec=45s
OnUnitActiveSec=6h
[Install]
WantedBy=timers.target
EOF

systemctl daemon-reload
systemctl enable -q qianliyan-cloud caddy haproxy coturn qianliyan-turn-cert.timer
systemctl restart qianliyan-cloud
systemctl restart caddy
systemctl restart haproxy
systemctl restart coturn
systemctl start qianliyan-turn-cert.timer

# the certificate usually arrives within a minute of Caddy starting
for i in $(seq 1 24); do
  /usr/local/sbin/qianliyan-turn-cert || true
  [ -s /etc/coturn-certs/turn.crt ] && break
  sleep 5
done

echo "== done. expert page: https://$HOST/   health: https://$HOST/healthz"
