# Running a shared exchange on GCP

This puts the exchange on a VM that students can reach from anywhere, with each
student holding their own token.

## Why there is no IAP in front of it

The obvious instinct is to hide the server behind Identity-Aware Proxy. You
cannot: IAP forwards **TCP**, and the exchange is UDP. `gcloud compute
start-iap-tunnel` describes itself as a TCP forwarding tunnel and offers no UDP
mode, and the GCP load balancers that do carry UDP are passthrough balancers
with no IAP in front of them.

That is just as well, because tunnelling the exchange over TCP would also ruin
the course. A TCP tunnel delivers everything, in order, exactly once. Run
`--link lossy` through one and the loss is quietly repaired underneath the
students before they ever see it, which deletes the point of Phase 1 and most of
Phase 2.

So authentication happens inside the protocol instead, with a token in `HELLO`.
IAP does still have a use here, for the dashboard, which is ordinary HTTP over
TCP — see the end of this file.

## Make a roster

Put one team name per line in a file, then mint the tokens:

```bash
cd ../exchange-server && ./build.sh
printf 'ada\ngrace\nlinus\n' > names.txt
java -jar dist/xchg-server.jar --make-roster names.txt > roster.csv
```

That writes `token,team` lines. Keep the file; send each student the token on
their own line, privately. Anyone holding a token can trade as that team, so
treat it like a password — though the worst case is a spoiled leaderboard
rather than anything that matters.

## Deploy

```bash
./deploy.sh roster.csv
```

It creates an `e2-small` running Debian, installs a JRE, opens the two ports,
copies up the jar and the roster, and starts the server under systemd so it
survives reboots. Re-running it is how you push a new jar or an updated roster;
every step is idempotent.

At the end it prints the address students connect to.

## What is exposed, and why that is all right

UDP 9001 is open to the world. There is no sensible address range to allow when
students work from halls, from home and from eduroam, so the roster does the
authenticating instead.

That makes two properties of the server load-bearing rather than nice to have.
An unknown token gets a single 25-byte refusal, which is *less* than the packet
that asked for it, so the port cannot be used to bounce amplified traffic at
somebody else. Before tokens, one 16-byte `HELLO` drew back 302 bytes across 11
packets — a 19× amplifier, and the sort of thing that gets a project suspended
rather than emailed about. And after enough failures from an address that holds
no live session, the server stops answering it at all, which stops both brute
force and reflection.

An address that already has a working session is never silenced, because a
spoofed source can never have logged in, and a whole cohort can sit behind one
campus NAT. Without that exemption a few students mistyping tokens would lock
out everyone sharing their address.

The dashboard on port 9000 is public too, since students are allowed to see each
other's work. It shows team names, positions, P&L and packet logs. There is no
real money and no personal data beyond whatever the team names give away, but it
is worth knowing that it is on the open internet.

## Gating the dashboard, if you change your mind

The UI is TCP, so IAP does work for it, and the easy route needs no load
balancer, no domain and no certificate:

```bash
gcloud compute firewall-rules delete xchg-web            # stop exposing it
gcloud compute start-iap-tunnel xchg-exchange 9000 \
    --zone europe-west2-c --local-host-port=localhost:9000
```

Then open <http://localhost:9000/>. You are authenticated by IAP as yourself,
and nobody else can reach it. The drawback is that students cannot see the
leaderboard this way without `gcloud` and an IAM grant each, so this suits
putting it on a projector rather than letting them watch from their own machines.

A full HTTPS load balancer with IAP would let students log in with their Google
accounts, but it needs a domain, a certificate and an OAuth consent screen,
which is a lot of setup for a leaderboard.

## Running it

```bash
# watch it live
gcloud compute ssh xchg-exchange --zone europe-west2-c \
    --command 'sudo journalctl -u xchg -f'

# fetch the marking record
gcloud compute scp xchg-exchange:/opt/xchg/journal.csv . --zone europe-west2-c

# turn it off between labs; the disk and the IP survive
gcloud compute instances stop xchg-exchange --zone europe-west2-c
```

`journal.csv` accumulates every order and trade with the session and team that
caused it. It is the only thing on the VM worth keeping, so copy it down before
you delete anything.

Stop the instance between labs. An `e2-small` costs a few pounds a month running
continuously and almost nothing stopped.

## Honest limitations

These scripts have not been run against a live GCP project from here — there was
no project to run them against. Every `gcloud` flag they use was checked against
the installed CLI, and both scripts pass `bash -n`, but the first real run may
still want a nudge: the usual candidates are the zone, a project without Compute
Engine enabled, and the first-boot sleep being too short on a slow morning.

There is one server and no failover. If the VM dies mid-lab, students lose their
positions, because nothing about the exchange is persisted by design. Restart it
and they reconnect into fresh accounts.
