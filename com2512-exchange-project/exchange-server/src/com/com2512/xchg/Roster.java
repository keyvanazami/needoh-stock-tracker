package com.com2512.xchg;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Who is allowed to trade, and under what name.
 *
 * On a laptop there is no roster and the string in HELLO is simply taken as a
 * team name, which is how Phase 1 and 2 are developed. On a shared server a
 * roster is loaded and that same string must be a token the roster knows;
 * the team name then comes from the roster rather than from the client, so a
 * student cannot trade under somebody else's name.
 *
 * Tokens avoid characters that are easy to misread when typed from a handout:
 * no 0/O, no 1/I/L. Case and dashes are ignored on the way in.
 */
public final class Roster {

    /** 30 unambiguous characters; 16 of them is about 78 bits. */
    private static final String ALPHABET = "23456789ABCDEFGHJKMNPQRSTVWXYZ";
    private static final int TOKEN_CHARS = 16;
    private static final int GROUP = 4;

    private final Map<String, String> tokenToTeam = new LinkedHashMap<>();
    private final boolean enabled;

    private Roster(boolean enabled) { this.enabled = enabled; }

    /** A roster that authenticates nobody: any string is taken as a team name. */
    public static Roster open() { return new Roster(false); }

    public boolean enabled() { return enabled; }
    public int size() { return tokenToTeam.size(); }

    /** Ignore case, dashes and spaces, so a token survives being typed out. */
    public static String normalise(String raw) {
        StringBuilder b = new StringBuilder();
        for (char c : raw.toUpperCase(java.util.Locale.ROOT).toCharArray())
            if (ALPHABET.indexOf(c) >= 0) b.append(c);
        return b.toString();
    }

    /** The team this token belongs to, or null if it belongs to nobody. */
    public String teamFor(String presented) {
        return tokenToTeam.get(normalise(presented));
    }

    /**
     * Load "token,team" lines. Blank lines and lines starting with # are
     * ignored. A malformed or duplicate entry is an error rather than a
     * warning: a roster that is half-loaded would silently lock students out.
     */
    public static Roster load(Path path) throws IOException {
        Roster r = new Roster(true);
        List<String> lines = Files.readAllLines(path, StandardCharsets.UTF_8);
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i).trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            int comma = line.indexOf(',');
            if (comma < 0)
                throw new IOException(path + " line " + (i + 1) + ": expected token,team");
            String token = normalise(line.substring(0, comma));
            String team = line.substring(comma + 1).trim();
            if (token.length() < 8)
                throw new IOException(path + " line " + (i + 1) + ": token too short");
            if (team.isEmpty())
                throw new IOException(path + " line " + (i + 1) + ": no team name");
            if (team.length() > 24) team = team.substring(0, 24);
            team = team.replaceAll("[^\\x20-\\x7E]", "").trim();
            String prior = r.tokenToTeam.put(token, team);
            if (prior != null)
                throw new IOException(path + " line " + (i + 1) + ": duplicate token");
        }
        if (r.tokenToTeam.isEmpty())
            throw new IOException(path + ": no entries");
        return r;
    }

    public static String newToken(SecureRandom rng) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < TOKEN_CHARS; i++) {
            if (i > 0 && i % GROUP == 0) b.append('-');
            b.append(ALPHABET.charAt(rng.nextInt(ALPHABET.length())));
        }
        return b.toString();
    }

    /** Mint one token per name and print the roster to stdout. */
    public static void mint(List<String> teams) {
        SecureRandom rng = new SecureRandom();
        List<String> out = new ArrayList<>();
        for (String team : teams) {
            String t = team.trim();
            if (t.isEmpty() || t.startsWith("#")) continue;
            out.add(newToken(rng) + "," + t);
        }
        System.out.println("# XCHG/1 roster: token,team");
        System.out.println("# Give each student their own line's token. Keep this file on the");
        System.out.println("# server and pass it with --roster. Anyone holding a token can");
        System.out.println("# trade as that team, so send them privately.");
        for (String line : out) System.out.println(line);
        System.err.println("minted " + out.size() + " tokens");
    }
}
