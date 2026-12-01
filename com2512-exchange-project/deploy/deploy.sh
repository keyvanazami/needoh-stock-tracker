#!/usr/bin/env bash
#
# Put the exchange on a GCP VM that students can reach from anywhere.
#
#   ./deploy.sh roster.csv
#
# Needs gcloud, authenticated, with a project set. Safe to re-run: every step
# is idempotent, so this is also how you push a new jar or a new roster.
#
# The UDP port is open to the world on purpose. Students connect from halls,
# from home and from eduroam, and there is no sensible address range to allow.
# What protects it is the roster: an unknown token gets a 25-byte refusal and,
# after enough failures from an address with no live session, silence.
set -euo pipefail

NAME="${XCHG_VM:-xchg-exchange}"
ZONE="${XCHG_ZONE:-europe-west2-c}"
MACHINE="${XCHG_MACHINE:-e2-small}"
UDP_PORT=9001
WEB_PORT=9000

HERE="$(cd "$(dirname "$0")" && pwd)"
JAR="$HERE/../exchange-server/dist/xchg-server.jar"
ROSTER="${1:-}"

if [[ -z "$ROSTER" || ! -f "$ROSTER" ]]; then
  echo "usage: $0 <roster.csv>" >&2
  echo "  make one with: java -jar xchg-server.jar --make-roster names.txt > roster.csv" >&2
  exit 2
fi
if [[ ! -f "$JAR" ]]; then
  echo "no jar at $JAR -- run ../exchange-server/build.sh first" >&2
  exit 2
fi
command -v gcloud >/dev/null || { echo "gcloud not found" >&2; exit 2; }

PROJECT="$(gcloud config get-value project 2>/dev/null)"
[[ -n "$PROJECT" && "$PROJECT" != "(unset)" ]] || { echo "no project set: gcloud config set project ..." >&2; exit 2; }
echo "project $PROJECT, zone $ZONE, vm $NAME"

# Idempotent, and the usual reason a first run fails on a fresh project.
echo "making sure Compute Engine is enabled ..."
gcloud services enable compute.googleapis.com --quiet

# --- the VM -----------------------------------------------------------------
if ! gcloud compute instances describe "$NAME" --zone "$ZONE" >/dev/null 2>&1; then
  echo "creating $NAME ..."
  gcloud compute instances create "$NAME" \
    --zone "$ZONE" \
    --machine-type "$MACHINE" \
    --image-family debian-12 --image-project debian-cloud \
    --boot-disk-size 20GB \
    --tags xchg-server \
    --metadata-from-file startup-script="$HERE/startup.sh"
  echo "waiting for first boot to install the JRE ..."
  for i in $(seq 1 30); do
    if gcloud compute ssh "$NAME" --zone "$ZONE" --quiet \
         --command 'test -x /usr/bin/java && test -d /opt/xchg' >/dev/null 2>&1; then
      echo "  ready after ~$((i * 10))s"
      break
    fi
    sleep 10
    [[ $i -eq 30 ]] && { echo "VM never finished its startup script; check:" >&2
      echo "  gcloud compute ssh $NAME --zone $ZONE --command 'sudo journalctl -u google-startup-scripts'" >&2
      exit 1; }
  done
else
  echo "$NAME already exists, reusing it"
fi

# --- firewall ---------------------------------------------------------------
# Open to the world: the roster is what does the authenticating.
gcloud compute firewall-rules describe xchg-udp >/dev/null 2>&1 || \
  gcloud compute firewall-rules create xchg-udp \
    --direction INGRESS --allow "udp:${UDP_PORT}" \
    --source-ranges 0.0.0.0/0 --target-tags xchg-server \
    --description "XCHG/1 exchange; authenticated by roster token"

# The dashboard. Students are allowed to see each other's work, so it is
# public too. To gate it instead, delete this rule and reach the UI with
#   gcloud compute start-iap-tunnel VM 9000 --local-host-port=localhost:9000
# which works because the UI is TCP. The exchange itself cannot use IAP.
gcloud compute firewall-rules describe xchg-web >/dev/null 2>&1 || \
  gcloud compute firewall-rules create xchg-web \
    --direction INGRESS --allow "tcp:${WEB_PORT}" \
    --source-ranges 0.0.0.0/0 --target-tags xchg-server \
    --description "XCHG/1 dashboard"

# --- ship the build ---------------------------------------------------------
echo "copying jar, roster and unit file ..."
gcloud compute scp "$JAR" "$ROSTER" "$HERE/xchg.service" \
  "$NAME:/tmp/" --zone "$ZONE" --quiet

gcloud compute ssh "$NAME" --zone "$ZONE" --quiet --command "
  set -euo pipefail
  sudo install -o xchg -g xchg -m 0644 /tmp/xchg-server.jar /opt/xchg/xchg-server.jar
  sudo install -o xchg -g xchg -m 0600 /tmp/$(basename "$ROSTER") /opt/xchg/roster.csv
  sudo install -m 0644 /tmp/xchg.service /etc/systemd/system/xchg.service
  sudo touch /opt/xchg/journal.csv && sudo chown xchg:xchg /opt/xchg/journal.csv
  sudo systemctl daemon-reload
  sudo systemctl enable --now xchg
  sleep 2
  sudo systemctl is-active xchg
"

IP="$(gcloud compute instances describe "$NAME" --zone "$ZONE" \
      --format='get(networkInterfaces[0].accessConfigs[0].natIP)')"

cat <<DONE

the exchange is up.

  students connect to   ${IP}:${UDP_PORT}   (UDP)
  dashboard             http://${IP}:${WEB_PORT}/

Give each student the token on their own line of the roster. Tell them to put
it in HELLO where the team name used to go; the exchange takes the name from
the roster, so nobody can trade as anybody else.

  logs      gcloud compute ssh $NAME --zone $ZONE --command 'sudo journalctl -u xchg -f'
  journal   gcloud compute scp $NAME:/opt/xchg/journal.csv . --zone $ZONE
  restart   gcloud compute ssh $NAME --zone $ZONE --command 'sudo systemctl restart xchg'
  stop      gcloud compute instances stop $NAME --zone $ZONE
DONE
