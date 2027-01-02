package com.xxinyyy.adblocker;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;

/**
 * Pure rule-format logic, kept free of Android APIs so it can be unit
 * tested on a plain JVM (see tests/RuleLogicTest.java).
 */
final class RuleLogic {
    private RuleLogic() {}

    private static final java.util.regex.Pattern IFACE_PATTERN =
            java.util.regex.Pattern.compile("^[A-Za-z0-9_.-]{1,32}$");

    /**
     * A usable physical outbound interface for the root core. The core's
     * own TUN device (mihomo0) must never be chosen: after the old core
     * is stopped the device disappears, and a new core bound to it has
     * no working outbound path (device-wide断流). Other tunnel devices
     * and loopback are likewise not physical outbounds.
     */
    static boolean isValidOutboundIface(String iface) {
        if (iface == null) return false;
        String s = iface.trim();
        return IFACE_PATTERN.matcher(s).matches()
                && !"lo".equals(s) && !"mihomo0".equals(s)
                && !s.startsWith("tun") && !s.startsWith("utun");
    }

    /**
     * Convert v2ray-style xbg rules to mihomo domain-text format:
     * "domain:example.com" (domain + subdomains) becomes "+.example.com",
     * "full:example.com" (exact host only) stays "example.com".
     * Lines already in "+."/plain form and comments are preserved.
     * Returns the input unchanged (same reference) when nothing needs
     * converting, so callers can skip rewriting the file.
     */
    static byte[] normalizeXbgData(byte[] data) {
        String text = new String(data, StandardCharsets.UTF_8);
        boolean needs = false;
        for (String l : text.split("\n", -1)) {
            String s = l.trim();
            if (s.startsWith("domain:") || s.startsWith("full:")) { needs = true; break; }
        }
        if (!needs) return data;
        StringBuilder out = new StringBuilder(text.length() + 256);
        for (String l : text.split("\n", -1)) {
            String s = l.trim();
            if (s.startsWith("domain:")) {
                String host = s.substring("domain:".length()).trim();
                if (!host.isEmpty()) out.append("+.").append(host).append('\n');
            } else if (s.startsWith("full:")) {
                String host = s.substring("full:".length()).trim();
                if (!host.isEmpty()) out.append(host).append('\n');
            } else if (!l.isEmpty()) {
                out.append(l).append('\n');
            }
        }
        return out.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** Count effective rule entries in downloaded/normalized data. */
    static int countData(String id, byte[] bytes) {
        String text = new String(bytes, StandardCharsets.UTF_8);
        int count = 0;
        for (String l : text.split("\n")) {
            String s = l.trim();
            if ("awa".equals(id)) {
                if (s.startsWith("- DOMAIN,") || s.startsWith("- DOMAIN-SUFFIX,")) count++;
            } else if ("anti".equals(id)) {
                if (!s.isEmpty() && !s.startsWith("#")) count++;
            } else {
                if (s.startsWith("+.") || s.startsWith("domain:") || s.startsWith("full:")
                        || (!s.isEmpty() && !s.startsWith("#") && s.contains("."))) count++;
            }
        }
        return count;
    }

    /**
     * A downloaded rule set must not shrink drastically versus what is
     * already on disk; that pattern indicates a truncated/hijacked mirror
     * rather than a legitimate upstream change.
     */
    static boolean acceptableCount(int newCount, int oldCount) {
        if (newCount <= 0) return false;
        if (oldCount <= 0) return true;
        return newCount * 2 >= oldCount;
    }

    /**
     * Per-source download caps, sized from measured upstream files
     * (2027-01-02: anti 2.13 MiB, awa 33 KiB, xbg 12 KiB) with generous
     * headroom, so a hijacked/broken mirror cannot OOM the app or swap
     * in an oversized payload.
     */
    static int maxBytesFor(String id) {
        if ("anti".equals(id)) return 8 * 1024 * 1024;
        if ("awa".equals(id) || "xbg".equals(id)) return 1024 * 1024;
        return 1024 * 1024;
    }

    /**
     * Rule downloads may only ever talk to these hosts (initial URL and
     * every redirect hop). Anything else is treated as DNS hijacking /
     * mirror tampering and rejected.
     */
    static boolean isAllowedRuleHost(String id, String host) {
        if (host == null) return false;
        String h = host.toLowerCase(Locale.ROOT);
        if ("awa".equals(id)) {
            return h.equals("raw.githubusercontent.com")
                    || h.equals("gcore.jsdelivr.net")
                    || h.equals("cdn.jsdelivr.net")
                    || h.equals("fastly.jsdelivr.net");
        }
        if ("anti".equals(id)) {
            return h.equals("anti-ad.net")
                    || h.equals("raw.githubusercontent.com")
                    || h.equals("cdn.jsdelivr.net");
        }
        if ("xbg".equals(id)) {
            // bufanche.com plus this project's own repo mirror hosts.
            return h.equals("bufanche.com")
                    || h.equals("raw.githubusercontent.com")
                    || h.equals("cdn.jsdelivr.net");
        }
        return false;
    }

    /** Result of merging the three rule sources into one provider. */
    static final class MergedRules {
        /** mihomo domain-text payload: "+.domain" (suffix) / "domain" (exact). */
        final byte[] domainData;
        /** Canonical "IP-CIDR,addr/prefix" / "IP-CIDR6,addr/prefix" entries. */
        final List<String> ipCidrRules;
        final int domainCount;
        /** Per-source attribution for statistics (see AttributionIndex). */
        final AttributionIndex attribution;

        MergedRules(byte[] domainData, List<String> ipCidrRules, int domainCount,
                    AttributionIndex attribution) {
            this.domainData = domainData;
            this.ipCidrRules = Collections.unmodifiableList(ipCidrRules);
            this.domainCount = domainCount;
            this.attribution = attribution;
        }

        int totalCount() {
            return domainCount + ipCidrRules.size();
        }
    }

    /**
     * Compact per-source index used to attribute a merged-provider hit
     * back to the source that would have matched first in the old
     * three-provider layout (awa, then anti, then xbg), so per-rule
     * statistics keep their meaning after merging.
     *
     * Each source keeps two sorted long[] of 64-bit domain hashes
     * (suffix entries and exact entries separately): ~8 bytes per entry,
     * under 1 MiB total for the current ~117k entries, instead of
     * retaining 116k Java Strings in HashSets. Lookup is binary search.
     * A false attribution needs a 64-bit hash collision; with ~116k
     * entries the birthday probability is ~4e-10, negligible for
     * statistics (and the hash is deterministic, so behaviour is
     * stable across restarts for the same rule files).
     */
    static final class AttributionIndex {
        private final long[] awaSuffix;
        private final long[] awaExact;
        private final long[] antiSuffix;
        private final long[] antiExact;
        private final long[] xbgSuffix;
        private final long[] xbgExact;

        AttributionIndex(TreeSet<String> awaSuffix, TreeSet<String> awaExact,
                         TreeSet<String> antiSuffix, TreeSet<String> antiExact,
                         TreeSet<String> xbgSuffix, TreeSet<String> xbgExact) {
            this.awaSuffix = sortedHashes(awaSuffix);
            this.awaExact = sortedHashes(awaExact);
            this.antiSuffix = sortedHashes(antiSuffix);
            this.antiExact = sortedHashes(antiExact);
            this.xbgSuffix = sortedHashes(xbgSuffix);
            this.xbgExact = sortedHashes(xbgExact);
        }

        /**
         * Source id ("awa"/"anti"/"xbg") that would have matched first
         * for this host, or null if no source contains it. Exact entries
         * match only the host itself; suffix entries match the host and
         * every subdomain (every parent suffix is checked).
         */
        String attribute(String host) {
            String domain = validDomain(host);
            if (domain == null) return null;
            if (matches(awaSuffix, awaExact, domain)) return "awa";
            if (matches(antiSuffix, antiExact, domain)) return "anti";
            if (matches(xbgSuffix, xbgExact, domain)) return "xbg";
            return null;
        }

        int entryCount() {
            return awaSuffix.length + awaExact.length + antiSuffix.length
                    + antiExact.length + xbgSuffix.length + xbgExact.length;
        }

        /** Approximate retained heap: 8 bytes per hash plus array headers. */
        int approxBytes() {
            return entryCount() * 8 + 6 * 24;
        }

        private static boolean matches(long[] suffix, long[] exact, String domain) {
            if (Arrays.binarySearch(exact, domainHash(domain)) >= 0) return true;
            String candidate = domain;
            while (true) {
                if (Arrays.binarySearch(suffix, domainHash(candidate)) >= 0) return true;
                int dot = candidate.indexOf('.');
                if (dot < 0) return false;
                candidate = candidate.substring(dot + 1);
                if (!candidate.contains(".")) {
                    // A suffix entry is a registrable-style domain (validDomain
                    // requires a dot); a bare TLD can never be an entry.
                    return Arrays.binarySearch(suffix, domainHash(candidate)) >= 0;
                }
            }
        }

        private static long[] sortedHashes(TreeSet<String> domains) {
            long[] hashes = new long[domains.size()];
            int i = 0;
            for (String d : domains) hashes[i++] = domainHash(d);
            Arrays.sort(hashes);
            int unique = 0;
            for (int j = 0; j < hashes.length; j++) {
                if (j == 0 || hashes[j] != hashes[j - 1]) hashes[unique++] = hashes[j];
            }
            return unique == hashes.length ? hashes : Arrays.copyOf(hashes, unique);
        }
    }

    /** FNV-1a 64-bit over the normalized domain, splitmix64 finalizer. */
    static long domainHash(String domain) {
        long hash = 0xcbf29ce484222325L;
        for (int i = 0; i < domain.length(); i++) {
            hash ^= domain.charAt(i);
            hash *= 0x100000001b3L;
        }
        hash ^= hash >>> 30;
        hash *= 0xbf58476d1ce4e5b9L;
        hash ^= hash >>> 27;
        hash *= 0x94d049bb133111ebL;
        hash ^= hash >>> 31;
        return hash;
    }

    /** Build an attribution index directly from the three source files. */
    static AttributionIndex buildAttributionIndex(byte[] awaData, byte[] antiData,
                                                  byte[] xbgData) {
        TreeSet<String> awaSuffix = new TreeSet<String>();
        TreeSet<String> awaExact = new TreeSet<String>();
        TreeSet<String> antiSuffix = new TreeSet<String>();
        TreeSet<String> antiExact = new TreeSet<String>();
        TreeSet<String> xbgSuffix = new TreeSet<String>();
        TreeSet<String> xbgExact = new TreeSet<String>();
        parseAwa(awaData, awaSuffix, awaExact, new TreeSet<String>());
        parseDomainText(antiData, true, antiSuffix, antiExact);
        parseDomainText(xbgData, false, xbgSuffix, xbgExact);
        return new AttributionIndex(awaSuffix, awaExact, antiSuffix, antiExact,
                xbgSuffix, xbgExact);
    }

    // Sanity cap so a tampered AWA file cannot bloat the generated config
    // with inline IP rules (upstream ships ~13).
    private static final int MAX_IP_CIDR_RULES = 4096;

    /**
     * Merge anti-AD + 小报告 + AWAvenue into a single deduplicated domain
     * set. The three sources overlap heavily (measured 2027-01-02: sum
     * 117,646 vs union 116,599; AWA is almost a subset of anti), so loading
     * three providers wastes core memory and match time.
     *
     * Semantics are preserved per entry: suffix rules stay "+.domain",
     * exact-host rules stay plain "domain" (AWA DOMAIN and xbg full: are
     * exact and must not be broadened). An exact entry is dropped only
     * when a suffix rule for the same host already covers it. Matching is
     * case-insensitive and output is sorted, so regeneration is
     * deterministic. AWA IP-CIDR/IP-CIDR6 entries are extracted (syntax
     * validated, deduplicated, capped) for inline config rules, since
     * they cannot live in a domain-behavior provider.
     *
     * Input formats are the post-normalization local files: anti/xbg are
     * domain text ("+."/plain, with any leftover domain:/full: tolerated),
     * awa is classical YAML payload. Plain lines mean suffix in anti
     * (its raw format) but exact in xbg (converted full: entries).
     */
    static MergedRules mergeRules(byte[] awaData, byte[] antiData, byte[] xbgData) {
        // Parse per source first: the merged provider needs the union,
        // statistics attribution needs to know who contributed what.
        TreeSet<String> awaSuffix = new TreeSet<String>();
        TreeSet<String> awaExact = new TreeSet<String>();
        TreeSet<String> antiSuffix = new TreeSet<String>();
        TreeSet<String> antiExact = new TreeSet<String>();
        TreeSet<String> xbgSuffix = new TreeSet<String>();
        TreeSet<String> xbgExact = new TreeSet<String>();
        TreeSet<String> ipCidrs = new TreeSet<String>();
        parseAwa(awaData, awaSuffix, awaExact, ipCidrs);
        parseDomainText(antiData, true, antiSuffix, antiExact);
        parseDomainText(xbgData, false, xbgSuffix, xbgExact);
        AttributionIndex attribution = new AttributionIndex(
                awaSuffix, awaExact, antiSuffix, antiExact, xbgSuffix, xbgExact);
        TreeSet<String> suffix = new TreeSet<String>();
        suffix.addAll(awaSuffix);
        suffix.addAll(antiSuffix);
        suffix.addAll(xbgSuffix);
        TreeSet<String> exact = new TreeSet<String>();
        exact.addAll(awaExact);
        exact.addAll(antiExact);
        exact.addAll(xbgExact);
        exact.removeAll(suffix);
        TreeSet<String> lines = new TreeSet<String>();
        for (String d : suffix) lines.add("+." + d);
        lines.addAll(exact);
        StringBuilder out = new StringBuilder(1 << 21);
        out.append("# merged by XXINYYY-ADBlocker: anti-AD + AWAvenue + xbg, deduplicated\n");
        for (String line : lines) out.append(line).append('\n');
        List<String> ips = new ArrayList<String>(ipCidrs);
        if (ips.size() > MAX_IP_CIDR_RULES) ips = ips.subList(0, MAX_IP_CIDR_RULES);
        return new MergedRules(out.toString().getBytes(StandardCharsets.UTF_8),
                new ArrayList<String>(ips), lines.size(), attribution);
    }

    private static void parseAwa(byte[] data, TreeSet<String> suffix,
                                 TreeSet<String> exact, TreeSet<String> ipCidrs) {
        if (data == null) return;
        String text = new String(data, StandardCharsets.UTF_8);
        for (String raw : text.split("\n")) {
            String s = raw.trim();
            if (s.startsWith("- ")) s = s.substring(2).trim();
            else if (s.startsWith("-")) s = s.substring(1).trim();
            int comma = s.indexOf(',');
            if (comma < 0) continue;
            String type = s.substring(0, comma).trim().toUpperCase(Locale.ROOT);
            String value = s.substring(comma + 1).trim();
            int next = value.indexOf(',');
            if (next >= 0) value = value.substring(0, next).trim();
            if ("DOMAIN".equals(type)) {
                String d = validDomain(value);
                if (d != null) exact.add(d);
            } else if ("DOMAIN-SUFFIX".equals(type)) {
                String d = validDomain(value);
                if (d != null) suffix.add(d);
            } else if ("IP-CIDR".equals(type) || "IP-CIDR6".equals(type)) {
                String cidr = validCidr(type, value);
                if (cidr != null) ipCidrs.add(type + "," + cidr);
            }
            // Other classical types (DOMAIN-KEYWORD etc.) are not present
            // upstream and are intentionally not carried into the merge.
        }
    }

    private static void parseDomainText(byte[] data, boolean plainIsSuffix,
                                        TreeSet<String> suffix, TreeSet<String> exact) {
        if (data == null) return;
        String text = new String(data, StandardCharsets.UTF_8);
        for (String raw : text.split("\n")) {
            String s = raw.trim();
            if (s.isEmpty() || s.startsWith("#")) continue;
            boolean isSuffix = plainIsSuffix;
            if (s.startsWith("domain:")) {
                isSuffix = true;
                s = s.substring("domain:".length());
            } else if (s.startsWith("full:")) {
                isSuffix = false;
                s = s.substring("full:".length());
            } else if (s.startsWith("+.")) {
                isSuffix = true;
                s = s.substring(2);
            } else if (s.startsWith(".")) {
                isSuffix = true;
                s = s.substring(1);
            }
            String d = validDomain(s.trim());
            if (d == null) continue;
            if (isSuffix) suffix.add(d); else exact.add(d);
        }
    }

    /** Lowercased domain, or null if not a syntactically valid hostname. */
    static String validDomain(String value) {
        if (value == null) return null;
        String d = value.trim().toLowerCase(Locale.ROOT);
        if (d.endsWith(".")) d = d.substring(0, d.length() - 1);
        if (d.isEmpty() || d.length() > 253 || !d.contains(".")) return null;
        for (String label : d.split("\\.", -1)) {
            if (label.isEmpty() || label.length() > 63) return null;
            if (label.startsWith("-") || label.endsWith("-")) return null;
            for (int i = 0; i < label.length(); i++) {
                char c = label.charAt(i);
                boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                        || c == '-' || c == '_';
                if (!ok) return null;
            }
        }
        return d;
    }

    /** Canonical "addr/prefix" for a valid CIDR of the given type, else null. */
    static String validCidr(String type, String value) {
        if (value == null) return null;
        String v = value.trim().toLowerCase(Locale.ROOT);
        int slash = v.lastIndexOf('/');
        if (slash <= 0 || slash == v.length() - 1) return null;
        String addr = v.substring(0, slash);
        int prefix;
        try {
            prefix = Integer.parseInt(v.substring(slash + 1));
        } catch (NumberFormatException e) {
            return null;
        }
        if ("IP-CIDR".equals(type)) {
            if (prefix < 0 || prefix > 32) return null;
            String[] parts = addr.split("\\.", -1);
            if (parts.length != 4) return null;
            StringBuilder canon = new StringBuilder();
            for (String part : parts) {
                if (part.isEmpty() || part.length() > 3) return null;
                int octet;
                try {
                    octet = Integer.parseInt(part);
                } catch (NumberFormatException e) {
                    return null;
                }
                if (octet < 0 || octet > 255) return null;
                if (canon.length() > 0) canon.append('.');
                canon.append(octet);
            }
            return canon.toString() + "/" + prefix;
        }
        // IP-CIDR6: only literal IPv6 text reaches InetAddress, so no DNS.
        if (prefix < 0 || prefix > 128 || !addr.contains(":")) return null;
        for (int i = 0; i < addr.length(); i++) {
            char c = addr.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || c == ':';
            if (!ok) return null;
        }
        try {
            InetAddress parsed = InetAddress.getByName(addr);
            if (!(parsed instanceof Inet6Address)) return null;
            return parsed.getHostAddress().toLowerCase(Locale.ROOT) + "/" + prefix;
        } catch (Exception e) {
            return null;
        }
    }

    /** Extract validated IP-CIDR entries from AWA data (merge fallback). */
    static List<String> extractIpCidrRules(byte[] awaData) {
        TreeSet<String> suffix = new TreeSet<String>();
        TreeSet<String> exact = new TreeSet<String>();
        TreeSet<String> ipCidrs = new TreeSet<String>();
        parseAwa(awaData, suffix, exact, ipCidrs);
        List<String> ips = new ArrayList<String>(ipCidrs);
        if (ips.size() > MAX_IP_CIDR_RULES) ips = ips.subList(0, MAX_IP_CIDR_RULES);
        return new ArrayList<String>(ips);
    }

    static boolean looksLikeHtml(byte[] bytes) {
        String head = new String(bytes, 0, Math.min(bytes.length, 4096), StandardCharsets.UTF_8)
                .toLowerCase(Locale.ROOT);
        return head.contains("<html") || head.contains("<!doctype");
    }
}
