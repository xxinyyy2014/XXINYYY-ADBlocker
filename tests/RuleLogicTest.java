package com.xxinyyy.adblocker;

import java.nio.charset.StandardCharsets;

/**
 * Plain-JVM tests for RuleLogic (no JUnit/Gradle needed):
 *   javac -d /tmp/adblock-test src/com/xxinyyy/adblocker/RuleLogic.java tests/RuleLogicTest.java
 *   java -cp /tmp/adblock-test com.xxinyyy.adblocker.RuleLogicTest
 */
public class RuleLogicTest {
    private static int failures = 0;

    private static void check(String name, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        if (!ok) failures++;
    }

    public static void main(String[] args) {
        String xbg = "# 清单版本 2026122202\ndomain:ads.example.com\nfull:exact.example.com\n+.already.example.com\n";
        String converted = new String(
                RuleLogic.normalizeXbgData(xbg.getBytes(StandardCharsets.UTF_8)), StandardCharsets.UTF_8);
        check("xbg domain: -> +.", converted.contains("\n+.ads.example.com\n"));
        check("xbg full: -> exact", converted.contains("\nexact.example.com\n"));
        check("xbg keeps header", converted.startsWith("# 清单版本"));
        check("xbg keeps +. lines", converted.contains("+.already.example.com"));

        byte[] already = "+.a.example.com\nb.example.com\n".getBytes(StandardCharsets.UTF_8);
        check("xbg already-normalized is untouched",
                RuleLogic.normalizeXbgData(already) == already);

        check("count xbg converted", RuleLogic.countData("xbg",
                converted.getBytes(StandardCharsets.UTF_8)) == 3);
        check("count awa", RuleLogic.countData("awa",
                "payload:\n  - DOMAIN,a.com\n  - DOMAIN-SUFFIX,b.com\n  - IP-CIDR,1.2.3.0/24\n"
                        .getBytes(StandardCharsets.UTF_8)) == 2);
        check("count anti skips comments", RuleLogic.countData("anti",
                "# header\n+.a.com\n\n+.b.com\n".getBytes(StandardCharsets.UTF_8)) == 2);

        check("ratio: same size ok", RuleLogic.acceptableCount(1000, 1000));
        check("ratio: half ok", RuleLogic.acceptableCount(500, 1000));
        check("ratio: under half rejected", !RuleLogic.acceptableCount(499, 1000));
        check("ratio: no old file ok", RuleLogic.acceptableCount(10, 0));
        check("ratio: empty rejected", !RuleLogic.acceptableCount(0, 1000));

        check("html detection", RuleLogic.looksLikeHtml(
                "<!DOCTYPE html><html></html>".getBytes(StandardCharsets.UTF_8)));
        check("rules are not html", !RuleLogic.looksLikeHtml(
                "+.a.com\n".getBytes(StandardCharsets.UTF_8)));

        check("cap anti 8MiB", RuleLogic.maxBytesFor("anti") == 8 * 1024 * 1024);
        check("cap awa 1MiB", RuleLogic.maxBytesFor("awa") == 1024 * 1024);
        check("cap xbg 1MiB", RuleLogic.maxBytesFor("xbg") == 1024 * 1024);
        check("cap unknown defaults 1MiB", RuleLogic.maxBytesFor("nope") == 1024 * 1024);

        check("host awa raw ok", RuleLogic.isAllowedRuleHost("awa", "raw.githubusercontent.com"));
        check("host awa jsdelivr ok", RuleLogic.isAllowedRuleHost("awa", "fastly.jsdelivr.net"));
        check("host awa anti-ad rejected", !RuleLogic.isAllowedRuleHost("awa", "anti-ad.net"));
        check("host anti ok", RuleLogic.isAllowedRuleHost("anti", "anti-ad.net"));
        check("host anti jsdelivr ok", RuleLogic.isAllowedRuleHost("anti", "cdn.jsdelivr.net"));
        check("host anti gcore rejected", !RuleLogic.isAllowedRuleHost("anti", "gcore.jsdelivr.net"));
        check("host xbg ok", RuleLogic.isAllowedRuleHost("xbg", "bufanche.com"));
        check("host xbg subdomain rejected", !RuleLogic.isAllowedRuleHost("xbg", "evil.bufanche.com"));
        check("host xbg mirror raw ok", RuleLogic.isAllowedRuleHost("xbg", "raw.githubusercontent.com"));
        check("host xbg mirror jsdelivr ok", RuleLogic.isAllowedRuleHost("xbg", "cdn.jsdelivr.net"));
        check("host xbg other rejected", !RuleLogic.isAllowedRuleHost("xbg", "anti-ad.net"));
        check("host case-insensitive", RuleLogic.isAllowedRuleHost("anti", "Anti-AD.net"));
        check("host null rejected", !RuleLogic.isAllowedRuleHost("anti", null));
        check("host unknown id rejected", !RuleLogic.isAllowedRuleHost("nope", "anti-ad.net"));

        // --- merge/dedup ---
        String awa = "payload:\n"
                + "  - DOMAIN,Exact.Example.com\n"
                + "  - DOMAIN,covered.example.com\n"
                + "  - DOMAIN-SUFFIX,suffix.example.com\n"
                + "  - DOMAIN-SUFFIX,shared.example.com\n"
                + "  - IP-CIDR,1.2.3.0/24,no-resolve\n"
                + "  - IP-CIDR,1.2.3.0/24,no-resolve\n"
                + "  - IP-CIDR,999.1.1.1/32,no-resolve\n"
                + "  - IP-CIDR,10.0.0.0/33,no-resolve\n"
                + "  - IP-CIDR6,2001:db8::/32,no-resolve\n"
                + "  - IP-CIDR6,not-an-ip/64,no-resolve\n"
                + "  - DOMAIN-KEYWORD,ignored\n"
                + "  - DOMAIN,not a domain\n";
        String anti = "# header\n+.shared.example.com\n+.anti-only.example.com\nplain-anti.example.com\n";
        String xbg2 = "# 清单\ndomain:shared.example.com\nfull:exact.example.com\nfull:xbg-only.example.com\n+.covered.example.com\n";
        RuleLogic.MergedRules merged = RuleLogic.mergeRules(
                awa.getBytes(StandardCharsets.UTF_8),
                anti.getBytes(StandardCharsets.UTF_8),
                xbg2.getBytes(StandardCharsets.UTF_8));
        String mergedText = new String(merged.domainData, StandardCharsets.UTF_8);
        check("merge dedups overlap across sources",
                mergedText.indexOf("+.shared.example.com") == mergedText.lastIndexOf("+.shared.example.com"));
        check("merge keeps suffix as +.", mergedText.contains("\n+.suffix.example.com\n"));
        check("merge anti plain line is suffix", mergedText.contains("\n+.plain-anti.example.com\n"));
        check("merge xbg full: stays exact", mergedText.contains("\nxbg-only.example.com\n"));
        check("merge exact dropped when same-host suffix covers it",
                mergedText.contains("\nexact.example.com\n")
                        && !mergedText.contains("\ncovered.example.com\n")
                        && mergedText.contains("\n+.covered.example.com\n"));
        check("merge case-insensitive", !mergedText.contains("Exact.Example"));
        check("merge skips invalid/keyword lines",
                !mergedText.contains("not a domain") && !mergedText.contains("ignored"));
        // suffix: shared, suffix, anti-only, plain-anti, covered = 5
        // exact: exact, xbg-only = 2 (covered dropped, same-host suffix)
        check("merge domain count", merged.domainCount == 7);
        check("merge ip-cidr extracted+deduped", merged.ipCidrRules.size() == 2
                && merged.ipCidrRules.contains("IP-CIDR,1.2.3.0/24"));
        check("merge ip-cidr6 validated", merged.ipCidrRules.toString().contains("IP-CIDR6,2001:db8:"));
        check("merge total = domains + ip", merged.totalCount() == 9);
        check("merge deterministic sorted output",
                mergedText.indexOf("+.anti-only") < mergedText.indexOf("+.covered")
                        && mergedText.indexOf("+.covered") < mergedText.indexOf("+.plain-anti"));
        check("merge null sources tolerated",
                RuleLogic.mergeRules(null, null, null).domainCount == 0);
        check("validDomain rejects wildcard/space",
                RuleLogic.validDomain("*.example.com") == null
                        && RuleLogic.validDomain("a b.com") == null
                        && "example.com".equals(RuleLogic.validDomain("Example.COM.")));
        // --- attribution (awa > anti > xbg, as in three-provider layout) ---
        RuleLogic.AttributionIndex index = merged.attribution;
        check("attribution overlap credits awa",
                "awa".equals(index.attribute("shared.example.com")));
        check("attribution overlap subdomain credits awa",
                "awa".equals(index.attribute("www.shared.example.com")));
        check("attribution awa exact beats xbg exact",
                "awa".equals(index.attribute("exact.example.com")));
        check("attribution awa exact beats xbg suffix on same host",
                "awa".equals(index.attribute("covered.example.com")));
        check("attribution subdomain falls through to xbg suffix",
                "xbg".equals(index.attribute("sub.covered.example.com")));
        check("attribution anti suffix parent match",
                "anti".equals(index.attribute("a.b.anti-only.example.com")));
        check("attribution anti plain line is suffix",
                "anti".equals(index.attribute("www.plain-anti.example.com")));
        check("attribution xbg exact only",
                "xbg".equals(index.attribute("xbg-only.example.com")));
        check("attribution exact does not match subdomain",
                index.attribute("sub.xbg-only.example.com") == null
                        && index.attribute("sub.exact.example.com") == null);
        check("attribution case/trailing-dot insensitive",
                "awa".equals(index.attribute("WWW.Shared.Example.COM.")));
        check("attribution unknown domain is null",
                index.attribute("unknown.example.org") == null
                        && index.attribute("not a domain") == null
                        && index.attribute(null) == null);
        RuleLogic.AttributionIndex antiVsXbg = RuleLogic.buildAttributionIndex(
                null,
                "+.both.example.com\n+.parent.example.com\n".getBytes(StandardCharsets.UTF_8),
                "domain:both.example.com\nfull:sub.parent.example.com\n"
                        .getBytes(StandardCharsets.UTF_8));
        check("attribution anti beats xbg on overlap",
                "anti".equals(antiVsXbg.attribute("www.both.example.com")));
        check("attribution anti suffix beats xbg exact (provider order)",
                "anti".equals(antiVsXbg.attribute("sub.parent.example.com")));
        check("attribution index is compact hashes",
                index.entryCount() > 0 && index.approxBytes() == index.entryCount() * 8 + 144);

        check("iface wlan0 ok", RuleLogic.isValidOutboundIface("wlan0"));
        check("iface rmnet ok", RuleLogic.isValidOutboundIface("rmnet_data1"));
        check("iface mihomo0 rejected", !RuleLogic.isValidOutboundIface("mihomo0"));
        check("iface tun rejected", !RuleLogic.isValidOutboundIface("tun0")
                && !RuleLogic.isValidOutboundIface("utun3"));
        check("iface lo/null/empty rejected", !RuleLogic.isValidOutboundIface("lo")
                && !RuleLogic.isValidOutboundIface(null)
                && !RuleLogic.isValidOutboundIface(""));
        check("iface junk rejected", !RuleLogic.isValidOutboundIface("wlan0;rm")
                && !RuleLogic.isValidOutboundIface("a b"));

        check("validCidr rejects bad prefix/octet",
                RuleLogic.validCidr("IP-CIDR", "1.2.3.0/33") == null
                        && RuleLogic.validCidr("IP-CIDR", "1.2.3.256/24") == null
                        && "1.2.3.0/24".equals(RuleLogic.validCidr("IP-CIDR", "1.2.3.0/24")));

        if (failures > 0) {
            System.out.println(failures + " test(s) failed");
            System.exit(1);
        }
        System.out.println("all tests passed");
    }
}
