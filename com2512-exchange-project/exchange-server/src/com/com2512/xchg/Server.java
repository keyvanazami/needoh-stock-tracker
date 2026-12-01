package com.com2512.xchg;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The XCHG/1 UDP endpoint: one socket, one receive loop, soft session state.
 *
 * Because UDP has no connections, "who is this" is answered by the source
 * address plus the SESSION field, and liveness is the server's own invention —
 * a session the server has not heard from within its TTL is reaped and its
 * resting orders cancelled. Students see that happen in the UI.
 */
public final class Server {

    public static final int HEARTBEAT_MS = 5000;
    public static final int SESSION_TTL_MS = 15000;
    public static final int RATE_LIMIT_PER_SEC = 200;
    /** How many client order ids a session is remembered by. */
    public static final int DEDUP_WINDOW = 512;

    public static final class Session {
        public final int id;
        public volatile String team;
        public final InetAddress addr;
        public final int port;
        public volatile long firstSeenMs = System.currentTimeMillis();
        public volatile long lastSeenMs = System.currentTimeMillis();
        public final AtomicLong rx = new AtomicLong();
        public final AtomicLong tx = new AtomicLong();
        public final AtomicLong rejected = new AtomicLong();
        public final AtomicLong orders = new AtomicLong();
        public final AtomicLong fills = new AtomicLong();
        /** Client seq accounting — how the server sees the student's stream. */
        public volatile int highestSeq = 0;
        public final AtomicLong gaps = new AtomicLong();
        public final AtomicLong dups = new AtomicLong();
        public final AtomicLong outOfOrder = new AtomicLong();
        final Set<Integer> seenSeq = java.util.Collections.synchronizedSet(new HashSet<>());
        /** Server's own outbound seq, so the student can detect loss inbound. */
        final AtomicInteger txSeq = new AtomicInteger(0);
        public final Set<Integer> subscriptions = java.util.Collections.synchronizedSet(new HashSet<>());
        /**
         * clOrdId -> the ACK we already sent for it. A retry carrying an id we
         * have seen is answered with the SAME ACK and never reaches the book,
         * which is what makes resending an order safe. Bounded, so an id that
         * falls out of the window is treated as new again -- see the spec.
         */
        final java.util.LinkedHashMap<Long, byte[]> seenOrders =
                new java.util.LinkedHashMap<>(16, 0.75f, false) {
                    @Override protected boolean removeEldestEntry(
                            java.util.Map.Entry<Long, byte[]> e) {
                        return size() > DEDUP_WINDOW;
                    }
                };
        public final AtomicLong deduped = new AtomicLong();
        volatile long rateWindowStart = System.currentTimeMillis();
        final AtomicInteger rateCount = new AtomicInteger();

        Session(int id, String team, InetAddress addr, int port) {
            this.id = id; this.team = team; this.addr = addr; this.port = port;
        }
        public String key() { return addr.getHostAddress() + ":" + port; }
        public boolean subscribedTo(int sym) {
            return subscriptions.contains(0) || subscriptions.contains(sym);
        }
    }

    /** One line in the UI's packet log. This is the main debugging aid. */
    public static final class LogEntry {
        public final long timeMs = System.currentTimeMillis();
        public final boolean inbound;
        public final String peer;
        public final String type;
        public final int session, seq, bytes;
        public final String verdict;   // "ok" or why it was rejected
        public final String detail;    // decoded fields, human readable
        public final String hex;
        LogEntry(boolean inbound, String peer, String type, int session, int seq,
                 int bytes, String verdict, String detail, String hex) {
            this.inbound = inbound; this.peer = peer; this.type = type;
            this.session = session; this.seq = seq; this.bytes = bytes;
            this.verdict = verdict; this.detail = detail; this.hex = hex;
        }
    }

    public final Exchange exchange;
    /** Who may trade. An open roster accepts any name, as on a laptop. */
    public Roster roster = Roster.open();
    /** --no-dedup turns idempotency off, to demonstrate what it was doing. */
    public boolean dedup = true;

    /**
     * Failed logons per source address, so a public port cannot be used to
     * brute-force tokens or as a reflector. After FAILED_AUTH_LIMIT failures
     * inside FAILED_AUTH_WINDOW_MS we stop answering that address entirely:
     * silence is the only reply that cannot be amplified. Only FAILURES are
     * counted, so a student who logs in correctly is never affected.
     */
    public static final int FAILED_AUTH_LIMIT = 30;
    public static final long FAILED_AUTH_WINDOW_MS = 60_000;
    private final Map<String, long[]> failedAuth = new ConcurrentHashMap<>();
    public final AtomicLong authFailures = new AtomicLong();
    public final AtomicLong authSilenced = new AtomicLong();

    /**
     * True when this address has failed too often and should hear nothing.
     *
     * An address that already holds a live session is never silenced. The
     * threat this defends against is a SPOOFED source address being used to
     * bounce traffic at a victim, and a spoofed address can never have
     * completed a logon. Meanwhile a whole cohort can sit behind one campus
     * NAT, so without this exemption a few students mistyping their tokens
     * would lock out everyone sharing their public address.
     */
    private boolean authSilenced(String ip) {
        long[] st = failedAuth.get(ip);
        if (st == null) return false;
        for (Session live : sessions.values())
            if (live.addr.getHostAddress().equals(ip)) return false;
        if (System.currentTimeMillis() - st[1] > FAILED_AUTH_WINDOW_MS) {
            failedAuth.remove(ip);
            return false;
        }
        return st[0] >= FAILED_AUTH_LIMIT;
    }

    private void noteAuthFailure(String ip) {
        long now = System.currentTimeMillis();
        failedAuth.compute(ip, (k, st) -> {
            if (st == null || now - st[1] > FAILED_AUTH_WINDOW_MS) return new long[]{1, now};
            st[0]++;
            return st;
        });
        authFailures.incrementAndGet();
    }
    public final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final ArrayDeque<LogEntry> log = new ArrayDeque<>();
    private final int logCap;

    private final DatagramSocket socket;
    private final AtomicInteger nextSession = new AtomicInteger(1);
    /** Everything between this socket and the order book. See Link. */
    public final Link link;
    private final boolean verbose;
    private final ScheduledExecutorService timers = Executors.newScheduledThreadPool(2);

    private java.io.PrintWriter journal;

    /** Append orders and trades to a CSV, keyed by session. Nothing persists
     *  in the exchange itself; this is purely a record for marking. */
    public void openJournal(String path) {
        try {
            journal = new java.io.PrintWriter(new java.io.FileWriter(path, true), true);
            journal.println("# ts,kind,session,team,symbol,side,price,qty,status,orderId,clOrdId");
        } catch (Exception e) {
            System.err.println("could not open journal " + path + ": " + e);
        }
    }

    private void journal(String kind, int session, String team, String sym, String side,
                         int price, int qty, String status, long orderId, long clOrdId) {
        if (journal == null) return;
        journal.printf("%d,%s,%d,%s,%s,%s,%d,%d,%s,%d,%d%n",
                System.currentTimeMillis(), kind, session, team, sym, side,
                price, qty, status, orderId, clOrdId);
    }

    public final AtomicLong totalRx = new AtomicLong();
    public final AtomicLong totalTx = new AtomicLong();
    public final AtomicLong totalBad = new AtomicLong();
    public final AtomicLong totalDropped = new AtomicLong();
    public final long startedMs = System.currentTimeMillis();
    public final int udpPort;

    public Server(int udpPort, Exchange exchange, Link link, int logCap, boolean verbose)
            throws Exception {
        this.udpPort = udpPort;
        this.exchange = exchange;
        this.link = link;
        this.logCap = logCap;
        this.verbose = verbose;
        this.socket = new DatagramSocket(udpPort);
    }

    public void start(int mmIntervalMs) {
        timers.scheduleAtFixedRate(this::mmTick, mmIntervalMs, mmIntervalMs, TimeUnit.MILLISECONDS);
        timers.scheduleAtFixedRate(this::reapSessions, 2000, 2000, TimeUnit.MILLISECONDS);
        Thread t = new Thread(this::receiveLoop, "xchg-udp");
        t.setDaemon(false);
        t.start();
    }

    // ---- receive loop -----------------------------------------------------

    private void receiveLoop() {
        byte[] buf = new byte[65535];
        while (!socket.isClosed()) {
            DatagramPacket dg = new DatagramPacket(buf, buf.length);
            try {
                socket.receive(dg);
            } catch (Exception e) {
                if (!socket.isClosed()) System.err.println("receive failed: " + e);
                continue;
            }
            totalRx.incrementAndGet();
            final InetAddress addr = dg.getAddress();
            final int port = dg.getPort();
            final String peer = addr.getHostAddress() + ":" + port;
            final int len = dg.getLength();

            // The receive buffer is reused, and the link may hold a datagram for
            // a while, so hand it a copy it can keep.
            byte[] copy = java.util.Arrays.copyOfRange(dg.getData(), dg.getOffset(),
                    dg.getOffset() + len);
            // Peek at the type for type-scoped rules. This is pre-validation, so
            // it is a guess: a corrupted datagram's "type" is whatever byte 3 is.
            int peekType = len > 3 ? copy[3] & 0xFF : -1;

            link.submit(Link.Dir.IN, copy, len, peekType,
                    (data, n, outcome) -> onInbound(data, n, outcome, addr, port, peer));
        }
    }

    /** A datagram that survived the inbound link, now with its real decode. */
    private void onInbound(byte[] data, int len, Link.Outcome outcome,
                           InetAddress addr, int port, String peer) {
        String hex = Packet.hex(data, 0, Math.min(len, 48));
        if (!outcome.delivered) {
            totalDropped.incrementAndGet();
            addLog(new LogEntry(true, peer, "?", 0, 0, len, outcome.verdict,
                    outcome.note, hex));
            return;
        }
        try {
            Packet p = Packet.decode(data, len);
            handle(p, addr, port, peer, len, hex, outcome);
        } catch (Packet.BadPacket bad) {
            totalBad.incrementAndGet();
            addLog(new LogEntry(true, peer, "?", 0, 0, len,
                    Packet.errorName(bad.code), note(outcome, bad.getMessage()), hex));
            // Reply anyway, best effort: we cannot trust the session or seq
            // in a packet that did not decode, so both go out as 0.
            send(addr, port, null, Packet.T_ERROR,
                    Packet.errorPayload(bad.code, 0, bad.getMessage()));
        } catch (Exception e) {
            totalBad.incrementAndGet();
            addLog(new LogEntry(true, peer, "?", 0, 0, len, "E_PAYLOAD",
                    note(outcome, "payload shorter than its message type requires"), hex));
            send(addr, port, null, Packet.T_ERROR,
                    Packet.errorPayload(Packet.E_PAYLOAD, 0,
                            "payload too short for message type"));
        }
    }

    /** Prefix a log detail with what the link did to the packet, if anything. */
    private static String note(Link.Outcome o, String detail) {
        return (o == null || o.note.isEmpty()) ? detail : "[" + o.note + "] " + detail;
    }

    /** Inbound log entry whose detail is prefixed with what the link did. */
    private LogEntry inEntry(Link.Outcome lo, String peer, String type, int session,
                             int seq, int len, String verdict, String detail, String hex) {
        return new LogEntry(true, peer, type, session, seq, len, verdict,
                note(lo, detail), hex);
    }

    private void handle(Packet p, InetAddress addr, int port, String peer, int len,
                        String hex, Link.Outcome lo) throws Exception {
        String key = addr.getHostAddress() + ":" + port;

        if (p.type == Packet.T_HELLO) {
            String credential = "";
            if (p.payload.length >= 1) {
                int n = p.payload[0] & 0xFF;
                if (n > 0 && 1 + n <= p.payload.length)
                    credential = new String(p.payload, 1, n, StandardCharsets.US_ASCII);
            }

            String team;
            if (roster.enabled()) {
                // A public port: the string must be a token we issued, and the
                // team name comes from the roster so nobody can trade as
                // somebody else.
                String ip = addr.getHostAddress();
                if (authSilenced(ip)) {
                    authSilenced.incrementAndGet();
                    addLog(inEntry(lo, peer, "HELLO", p.session, p.seq, len, "silenced",
                            "too many failed logons from " + ip + "; not replying", hex));
                    return;                      // the only unamplifiable reply
                }
                team = roster.teamFor(credential);
                if (team == null) {
                    noteAuthFailure(ip);
                    addLog(inEntry(lo, peer, "HELLO", p.session, p.seq, len, "E_AUTH",
                            "token not on the roster", hex));
                    send(addr, port, null, Packet.T_ERROR,
                            Packet.errorPayload(Packet.E_AUTH, p.seq, "bad token"));
                    return;
                }
            } else {
                // A laptop: no roster, so the string is just a name.
                team = credential.replaceAll("[^\\x20-\\x7E]", "").trim();
                if (team.isEmpty()) team = "anon";
                if (team.length() > 24) team = team.substring(0, 24);
            }

            Session s = sessions.get(key);
            if (s == null) {
                s = new Session(allocSessionId(), team, addr, port);
                sessions.put(key, s);
                exchange.openAccount(s.id);     // phase 2: seed cash and stock
            } else {
                s.team = team;              // re-HELLO keeps the session id
            }
            s.lastSeenMs = System.currentTimeMillis();
            s.rx.incrementAndGet();
            s.subscriptions.add(0);         // subscribe to everything by default
            noteSeq(s, p.seq);
            addLog(inEntry(lo, peer, "HELLO", p.session, p.seq, len, "ok",
                    "team=\"" + team + "\" -> session " + s.id, hex));
            sendWelcome(s);
            sendAccount(s);
            publishQuote(s, 0);
            return;
        }

        Session s = sessions.get(key);
        if (s == null) {
            addLog(inEntry(lo, peer, Packet.typeName(p.type), p.session, p.seq, len,
                    "E_NOHELLO", "no session for " + key + "; send HELLO first", hex));
            send(addr, port, null, Packet.T_ERROR,
                    Packet.errorPayload(Packet.E_NOHELLO, p.seq, "send HELLO first"));
            return;
        }
        if (p.session != s.id) {
            s.rejected.incrementAndGet();
            addLog(inEntry(lo, peer, Packet.typeName(p.type), p.session, p.seq, len,
                    "E_SESSION", "SESSION " + p.session + " but this address holds session " + s.id, hex));
            send(addr, port, s, Packet.T_ERROR, Packet.errorPayload(Packet.E_SESSION, p.seq,
                    "wrong session, yours is " + s.id));
            return;
        }

        long now = System.currentTimeMillis();
        if (now - s.rateWindowStart >= 1000) { s.rateWindowStart = now; s.rateCount.set(0); }
        if (s.rateCount.incrementAndGet() > RATE_LIMIT_PER_SEC) {
            s.rejected.incrementAndGet();
            addLog(inEntry(lo, peer, Packet.typeName(p.type), p.session, p.seq, len,
                    "E_RATE", "over " + RATE_LIMIT_PER_SEC + " packets/sec", hex));
            send(addr, port, s, Packet.T_ERROR, Packet.errorPayload(Packet.E_RATE, p.seq,
                    "rate limit " + RATE_LIMIT_PER_SEC + "/s"));
            return;
        }

        s.lastSeenMs = now;
        s.rx.incrementAndGet();
        noteSeq(s, p.seq);

        switch (p.type) {
            case Packet.T_ORDER:    onOrder(s, p, peer, len, hex, lo); break;
            case Packet.T_CANCEL:   onCancel(s, p, peer, len, hex, lo); break;
            case Packet.T_SUBSCRIBE: onSubscribe(s, p, peer, len, hex, lo); break;
            case Packet.T_PING:     onPing(s, p, peer, len, hex, lo); break;
            case Packet.T_BYE:
                addLog(inEntry(lo, peer, "BYE", p.session, p.seq, len, "ok",
                        "session " + s.id + " closed, resting orders cancelled", hex));
                exchange.cancelAllFor(s.id);
                exchange.closeAccount(s.id);
                sessions.remove(s.key());
                break;
            default:
                s.rejected.incrementAndGet();
                addLog(inEntry(lo, peer, Packet.typeName(p.type), p.session, p.seq, len,
                        "E_TYPE", "server does not accept this type from a client", hex));
                send(s, Packet.T_ERROR, Packet.errorPayload(Packet.E_TYPE, p.seq,
                        "unexpected type " + Packet.typeName(p.type)));
        }
    }

    /**
     * Next free session id. Must be unique: two traders sharing an id would
     * share an account and an order book identity. 0 means "no session yet"
     * and 0xFFFF is the market maker, so both are skipped.
     */
    private int allocSessionId() {
        for (int tries = 0; tries < 0x10000; tries++) {
            int id = nextSession.getAndIncrement() & 0xFFFF;
            if (id == 0 || id == Exchange.MM_SESSION) continue;
            final int candidate = id;
            if (sessions.values().stream().noneMatch(x -> x.id == candidate)) return id;
        }
        throw new IllegalStateException("no free session ids");
    }

    /** Track gaps, duplicates and reordering in the client's seq stream. */
    private void noteSeq(Session s, int seq) {
        if (!s.seenSeq.add(seq)) { s.dups.incrementAndGet(); return; }
        if (s.seenSeq.size() > 4096) s.seenSeq.clear();
        if (seq > s.highestSeq + 1 && s.highestSeq != 0)
            s.gaps.addAndGet(seq - s.highestSeq - 1);
        if (seq < s.highestSeq) s.outOfOrder.incrementAndGet();
        if (seq > s.highestSeq) s.highestSeq = seq;
    }

    // ---- message handlers -------------------------------------------------

    private void onOrder(Session s, Packet p, String peer, int len, String hex,
                         Link.Outcome lo) {
        if (p.payload.length != 11) {
            s.rejected.incrementAndGet();
            addLog(inEntry(lo, peer, "ORDER", p.session, p.seq, len, "E_PAYLOAD",
                    "ORDER payload is " + p.payload.length + " bytes, spec says 11", hex));
            send(s, Packet.T_ERROR, Packet.errorPayload(Packet.E_PAYLOAD, p.seq,
                    "ORDER payload must be 11 bytes, got " + p.payload.length));
            return;
        }
        long clOrdId = Packet.getU32(p.payload, 0);
        int sym = Packet.getU16(p.payload, 4);
        int side = p.payload[6] & 0xFF;
        int price = Packet.getU16(p.payload, 7);
        int qty = Packet.getU16(p.payload, 9);

        // Idempotency. An order id we have already answered is a retry, not a
        // new order: replay the original ACK byte for byte and leave the book
        // alone. The reply is identical on purpose -- a client that gets the
        // same orderId back knows it was recognised rather than re-executed.
        byte[] prior = null;
        if (dedup) synchronized (s.seenOrders) { prior = s.seenOrders.get(clOrdId); }
        if (prior != null) {
            s.deduped.incrementAndGet();
            addLog(inEntry(lo, peer, "ORDER", p.session, p.seq, len, "deduped",
                    "clOrdId=" + clOrdId + " already booked; replaying the original ACK",
                    hex));
            send(s, Packet.T_ACK, prior);
            return;
        }

        Exchange.Result r = exchange.submit(s.id, clOrdId, sym, side, price, qty);
        s.orders.incrementAndGet();
        if (r.status == Packet.ST_REJECTED) s.rejected.incrementAndGet();
        s.fills.addAndGet(r.filledQty);

        Exchange.Symbol sy = exchange.symbol(sym);
        String detail = String.format("clOrdId=%d %s %s %d @ %d -> %s%s filled=%d resting=%d",
                clOrdId, sy == null ? ("sym" + sym) : sy.ticker,
                side == Packet.SIDE_BUY ? "BUY" : side == Packet.SIDE_SELL ? "SELL" : "side?" + side,
                qty, price, Packet.statusName(r.status),
                r.status == Packet.ST_REJECTED ? " (" + Packet.reasonName(r.reason) + ")" : "",
                r.filledQty, r.restQty);
        addLog(inEntry(lo, peer, "ORDER", p.session, p.seq, len, "ok", detail, hex));

        journal("order", s.id, s.team, sy == null ? String.valueOf(sym) : sy.ticker,
                side == Packet.SIDE_BUY ? "BUY" : "SELL", price, qty,
                Packet.statusName(r.status), r.orderId, clOrdId);
        for (Exchange.Trade t : r.trades) {
            Exchange.Symbol ts = exchange.symbol(t.symbol);
            journal("trade", s.id, s.team, ts == null ? "?" : ts.ticker,
                    t.aggressorSide == Packet.SIDE_BUY ? "BUY" : "SELL",
                    t.price, t.qty, "FILL", t.id, clOrdId);
        }
        byte[] ack = Packet.ackPayload(clOrdId, r.orderId, r.status, r.reason,
                r.filledQty, r.restQty);
        if (dedup) synchronized (s.seenOrders) { s.seenOrders.put(clOrdId, ack); }
        send(s, Packet.T_ACK, ack);
        // Reserving, filling and rejecting all move the balances, so refresh them.
        sendAccount(s);
        fanOutTrades(r.trades);
        sendAccountsFor(r.trades);
        // No QUOTE here on purpose. Market data is a steady periodic feed
        // published by the maker tick, NOT a reaction to each book change.
        // Otherwise the quote rate depends on how much you trade, a busy
        // client's N-sample average spans a shorter period of TIME than a
        // quiet one's, and the client that reads less of the feed ends up with
        // the better view. Measured: with per-trade quotes, a client dropping
        // 60% of its market data beat an attentive one on all five seeds.
    }

    private void onCancel(Session s, Packet p, String peer, int len, String hex,
                         Link.Outcome lo) {
        if (p.payload.length != 8) {
            s.rejected.incrementAndGet();
            addLog(inEntry(lo, peer, "CANCEL", p.session, p.seq, len, "E_PAYLOAD",
                    "CANCEL payload is " + p.payload.length + " bytes, spec says 8", hex));
            send(s, Packet.T_ERROR, Packet.errorPayload(Packet.E_PAYLOAD, p.seq,
                    "CANCEL payload must be 8 bytes, got " + p.payload.length));
            return;
        }
        long clOrdId = Packet.getU32(p.payload, 0);
        long orderId = Packet.getU32(p.payload, 4);
        Exchange.Result r = exchange.cancel(s.id, clOrdId, orderId);
        if (r.status == Packet.ST_REJECTED) s.rejected.incrementAndGet();
        addLog(inEntry(lo, peer, "CANCEL", p.session, p.seq, len, "ok",
                String.format("orderId=%d -> %s%s", orderId, Packet.statusName(r.status),
                        r.status == Packet.ST_REJECTED ? " (" + Packet.reasonName(r.reason) + ")" : ""),
                hex));
        send(s, Packet.T_ACK, Packet.ackPayload(clOrdId, orderId, r.status, r.reason,
                r.filledQty, r.restQty));
        sendAccount(s);                      // a cancel releases its reservation
    }

    private void onSubscribe(Session s, Packet p, String peer, int len, String hex,
                         Link.Outcome lo) {
        if (p.payload.length != 2) {
            s.rejected.incrementAndGet();
            addLog(inEntry(lo, peer, "SUBSCRIBE", p.session, p.seq, len, "E_PAYLOAD",
                    "SUBSCRIBE payload is " + p.payload.length + " bytes, spec says 2", hex));
            send(s, Packet.T_ERROR, Packet.errorPayload(Packet.E_PAYLOAD, p.seq,
                    "SUBSCRIBE payload must be 2 bytes, got " + p.payload.length));
            return;
        }
        int sym = Packet.getU16(p.payload, 0);
        if (sym != 0 && !exchange.knownSymbol(sym)) {
            addLog(inEntry(lo, peer, "SUBSCRIBE", p.session, p.seq, len, "E_PAYLOAD",
                    "unknown symbol id " + sym, hex));
            send(s, Packet.T_ERROR, Packet.errorPayload(Packet.E_PAYLOAD, p.seq,
                    "unknown symbol " + sym));
            return;
        }
        if (sym == 0) { s.subscriptions.clear(); s.subscriptions.add(0); }
        else { s.subscriptions.remove(0); s.subscriptions.add(sym); }
        addLog(inEntry(lo, peer, "SUBSCRIBE", p.session, p.seq, len, "ok",
                sym == 0 ? "all symbols" : ("symbol " + sym), hex));
        publishQuote(s, sym);
    }

    private void onPing(Session s, Packet p, String peer, int len, String hex,
                         Link.Outcome lo) {
        if (p.payload.length != 8) {
            s.rejected.incrementAndGet();
            addLog(inEntry(lo, peer, "PING", p.session, p.seq, len, "E_PAYLOAD",
                    "PING payload is " + p.payload.length + " bytes, spec says 8", hex));
            send(s, Packet.T_ERROR, Packet.errorPayload(Packet.E_PAYLOAD, p.seq,
                    "PING payload must be 8 bytes, got " + p.payload.length));
            return;
        }
        addLog(inEntry(lo, peer, "PING", p.session, p.seq, len, "ok",
                "echo=" + Packet.hex(p.payload), hex));
        send(s, Packet.T_PONG, p.payload.clone());
    }

    // ---- outbound ---------------------------------------------------------

    private void sendWelcome(Session s) {
        List<Exchange.Symbol> syms = exchange.symbols();
        byte[] pay = new byte[7 + syms.size() * 6];
        Packet.putU16(pay, 0, s.id);
        Packet.putU16(pay, 2, HEARTBEAT_MS);
        Packet.putU16(pay, 4, SESSION_TTL_MS);
        pay[6] = (byte) syms.size();
        int off = 7;
        for (Exchange.Symbol sy : syms) {
            Packet.putU16(pay, off, sy.id);
            byte[] t = String.format("%-4s", sy.ticker).getBytes(StandardCharsets.US_ASCII);
            System.arraycopy(t, 0, pay, off + 2, 4);
            off += 6;
        }
        send(s, Packet.T_WELCOME, pay);
    }

    /**
     * Push the authoritative cash and holdings. Sent on connect and whenever
     * they could have changed, so a client can reconcile its own accounting
     * against the exchange's and notice when the two have drifted apart.
     */
    private void sendAccount(Session s) {
        Account a = exchange.account(s.id);
        if (a == null) return;
        List<Exchange.Symbol> syms = exchange.symbols();
        byte[] pay = new byte[9 + syms.size() * 10];
        Packet.putU32(pay, 0, a.cash());
        Packet.putU32(pay, 4, a.reserved());
        pay[8] = (byte) syms.size();
        int off = 9;
        for (Exchange.Symbol sy : syms) {
            Packet.putU16(pay, off, sy.id);
            Packet.putU32(pay, off + 2, a.free(sy.id));
            Packet.putU32(pay, off + 6, a.onSale(sy.id));
            off += 10;
        }
        send(s, Packet.T_ACCOUNT, pay);
    }

    /** Push ACCOUNT to whichever live sessions these trades touched. */
    private void sendAccountsFor(List<Exchange.Trade> trades) {
        if (trades.isEmpty()) return;
        java.util.Set<Integer> touched = new HashSet<>();
        for (Exchange.Trade t : trades) { touched.add(t.buySession); touched.add(t.sellSession); }
        for (Session s : sessions.values())
            if (touched.contains(s.id)) sendAccount(s);
    }

    private void publishQuote(Session s, int sym) {
        for (Exchange.Symbol sy : exchange.symbols()) {
            if (sym != 0 && sy.id != sym) continue;
            if (!s.subscribedTo(sy.id)) continue;
            send(s, Packet.T_QUOTE, Packet.quotePayload(sy.id,
                    exchange.bestBid(sy.id), exchange.bidQty(sy.id),
                    exchange.bestAsk(sy.id), exchange.askQty(sy.id)));
        }
    }

    private void publishQuoteAll(int sym) {
        byte[] pay = Packet.quotePayload(sym, exchange.bestBid(sym), exchange.bidQty(sym),
                exchange.bestAsk(sym), exchange.askQty(sym));
        for (Session s : sessions.values())
            if (s.subscribedTo(sym)) send(s, Packet.T_QUOTE, pay);
    }

    private void fanOutTrades(List<Exchange.Trade> trades) {
        for (Exchange.Trade t : trades) {
            byte[] pay = Packet.tradePayload(t.symbol, t.price, t.qty, t.aggressorSide, t.id);
            for (Session s : sessions.values())
                if (s.subscribedTo(t.symbol)) send(s, Packet.T_TRADE, pay);
        }
    }

    private void send(Session s, int type, byte[] payload) {
        send(s.addr, s.port, s, type, payload);
    }

    /** Encode, hand to the link, and transmit whatever survives it. */
    private void send(InetAddress addr, int port, Session s, int type, byte[] payload) {
        int seq = (s == null) ? 0 : s.txSeq.incrementAndGet() & 0xFFFF;
        int sess = (s == null) ? 0 : s.id;
        byte[] dgram = Packet.encode(type, sess, seq, payload);
        String peer = addr.getHostAddress() + ":" + port;
        String detail = describeOutbound(type, payload);

        // An outbound ERROR transmitted successfully is still a rejection: log it
        // under the error's own name so the UI does not mark it green "ok" and
        // the inbound/outbound pair reads as one event.
        final String baseVerdict = (type == Packet.T_ERROR && dgram.length > Packet.HEADER_LEN)
                ? Packet.errorName(dgram[Packet.HEADER_LEN] & 0xFF) : "ok";

        link.submit(Link.Dir.OUT, dgram, dgram.length, type, (data, len, outcome) -> {
            if (!outcome.delivered) {
                totalDropped.incrementAndGet();
                addLog(new LogEntry(false, peer, Packet.typeName(type), sess, seq, len,
                        outcome.verdict, detail + " [" + outcome.note + "]",
                        Packet.hex(data, 0, Math.min(len, 48))));
                return;
            }
            try {
                socket.send(new DatagramPacket(data, len, addr, port));
                totalTx.incrementAndGet();
                if (s != null) s.tx.incrementAndGet();
                // The link may have corrupted the bytes on the way out. That is
                // the student's problem to detect, so log what actually left.
                String verdict = outcome.verdict.equals("ok") ? baseVerdict : outcome.verdict;
                addLog(new LogEntry(false, peer, Packet.typeName(type), sess, seq, len,
                        verdict, outcome.note.isEmpty() ? detail
                                : detail + " [" + outcome.note + "]",
                        Packet.hex(data, 0, Math.min(len, 48))));
            } catch (Exception e) {
                addLog(new LogEntry(false, peer, Packet.typeName(type), sess, seq, len,
                        "send failed", String.valueOf(e), ""));
            }
        });
    }

    private String describeOutbound(int type, byte[] p) {
        try {
            switch (type) {
                case Packet.T_QUOTE: {
                    Exchange.Symbol sy = exchange.symbol(Packet.getU16(p, 0));
                    return String.format("%s bid %d x%d / ask %d x%d",
                            sy == null ? "?" : sy.ticker, Packet.getU16(p, 2),
                            Packet.getU16(p, 4), Packet.getU16(p, 6), Packet.getU16(p, 8));
                }
                case Packet.T_TRADE: {
                    Exchange.Symbol sy = exchange.symbol(Packet.getU16(p, 0));
                    return String.format("%s %d @ %d aggressor=%s tradeId=%d",
                            sy == null ? "?" : sy.ticker, Packet.getU16(p, 4),
                            Packet.getU16(p, 2), (p[6] & 0xFF) == Packet.SIDE_BUY ? "BUY" : "SELL",
                            Packet.getU32(p, 7));
                }
                case Packet.T_ACK:
                    return String.format("clOrdId=%d orderId=%d %s%s filled=%d resting=%d",
                            Packet.getU32(p, 0), Packet.getU32(p, 4),
                            Packet.statusName(p[8] & 0xFF),
                            (p[8] & 0xFF) == Packet.ST_REJECTED
                                    ? " (" + Packet.reasonName(p[9] & 0xFF) + ")" : "",
                            Packet.getU16(p, 10), Packet.getU16(p, 12));
                case Packet.T_WELCOME:
                    return String.format("session=%d heartbeat=%dms ttl=%dms symbols=%d",
                            Packet.getU16(p, 0), Packet.getU16(p, 2), Packet.getU16(p, 4),
                            p[6] & 0xFF);
                case Packet.T_ERROR: {
                    int n = p[3] & 0xFF;
                    return Packet.errorName(p[0] & 0xFF) + ": "
                            + new String(p, 4, Math.min(n, p.length - 4), StandardCharsets.US_ASCII);
                }
                case Packet.T_ACCOUNT: {
                    StringBuilder b = new StringBuilder();
                    b.append("cash ").append(Packet.getU32(p, 0));
                    long res = Packet.getU32(p, 4);
                    if (res > 0) b.append(" (+").append(res).append(" reserved)");
                    int cnt = p[8] & 0xFF;
                    for (int i = 0; i < cnt; i++) {
                        int o = 9 + i * 10;
                        Exchange.Symbol sy = exchange.symbol(Packet.getU16(p, o));
                        long free = Packet.getU32(p, o + 2), sale = Packet.getU32(p, o + 6);
                        if (free + sale == 0) continue;
                        b.append("  ").append(sy == null ? "?" : sy.ticker)
                         .append(' ').append(free + sale);
                        if (sale > 0) b.append(" (").append(sale).append(" on sale)");
                    }
                    return b.toString();
                }
                case Packet.T_PONG:
                    return "echo=" + Packet.hex(p);
                default:
                    return Packet.hex(p);
            }
        } catch (Exception e) {
            return Packet.hex(p);
        }
    }

    // ---- timers -----------------------------------------------------------

    private void mmTick() {
        try {
            List<Exchange.Trade> trades = exchange.marketMakerTick();
            fanOutTrades(trades);
            sendAccountsFor(trades);
            for (Exchange.Symbol sy : exchange.symbols()) publishQuoteAll(sy.id);
        } catch (Exception e) {
            System.err.println("market maker tick failed: " + e);
        }
    }

    private void reapSessions() {
        long now = System.currentTimeMillis();
        for (Session s : new ArrayList<>(sessions.values())) {
            if (now - s.lastSeenMs > SESSION_TTL_MS) {
                exchange.cancelAllFor(s.id);
                exchange.closeAccount(s.id);
                sessions.remove(s.key());
                addLog(new LogEntry(false, s.key(), "-", s.id, 0, 0, "session expired",
                        "silent for more than " + SESSION_TTL_MS
                        + "ms; resting orders cancelled. Send PING to keep a session alive.", ""));
                if (verbose) System.out.println("session " + s.id + " (" + s.team + ") expired");
            }
        }
    }

    // ---- log --------------------------------------------------------------

    private void addLog(LogEntry e) {
        synchronized (log) {
            log.addLast(e);
            while (log.size() > logCap) log.pollFirst();
        }
        if (verbose) {
            System.out.printf("%s %-5s %-9s sess=%-5d seq=%-5d %3dB  %-16s %s%n",
                    e.inbound ? "<<" : ">>", e.inbound ? "in" : "out", e.type,
                    e.session, e.seq, e.bytes, e.verdict, e.detail);
        }
    }

    public List<LogEntry> recentLog(int max) {
        synchronized (log) {
            List<LogEntry> out = new ArrayList<>(log);
            java.util.Collections.reverse(out);
            return out.size() > max ? new ArrayList<>(out.subList(0, max)) : out;
        }
    }

    public List<Session> sessionList() {
        List<Session> out = new ArrayList<>(sessions.values());
        out.sort((a, b) -> Integer.compare(a.id, b.id));
        return out;
    }

    public void close() {
        if (journal != null) journal.close();
        timers.shutdownNow();
        link.close();
        socket.close();
    }
}
