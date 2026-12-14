import java.util.*;

/**
 * Dependency-free tests. Run:  javac Alerts.java AlertsTest.java && java AlertsTest
 */
public class AlertsTest {
    static int passed = 0, failed = 0;

    static final String H = "date,endpoint,p95_ms,error_rate\n";

    static String p95Rows(String ep, String... dayVal) {
        StringBuilder sb = new StringBuilder();
        for (String dv : dayVal) {
            String[] x = dv.split(" ");
            sb.append(String.format("2026-09-%02d,%s,%s,0.001%n", Integer.parseInt(x[0]), ep, x[1]));
        }
        return sb.toString();
    }

    static String errRows(String ep, String... dayErr) {
        StringBuilder sb = new StringBuilder();
        for (String de : dayErr) {
            String[] x = de.split(" ");
            sb.append(String.format("2026-09-%02d,%s,100,%s%n", Integer.parseInt(x[0]), ep, x[1]));
        }
        return sb.toString();
    }

    static List<String> run(String csvBody, String rulesJson) {
        return Alerts.run(Arrays.asList((H + csvBody).split("\\R")), rulesJson).lines();
    }

    static Alerts.Result runFull(String csvWithHeader, String rulesJson) {
        return Alerts.run(Arrays.asList(csvWithHeader.split("\\R")), rulesJson);
    }

    static void check(String name, Object expected, Object actual) {
        if (Objects.equals(expected, actual)) {
            passed++;
            System.out.println("  ok   " + name);
        } else {
            failed++;
            System.out.println("  FAIL " + name + "\n       expected: " + expected + "\n       actual:   " + actual);
        }
    }

    static List<String> L(String... s) { return Arrays.asList(s); }

    static String sla(int n, int cooldown) {
        return "[{\"id\":\"1\",\"endpoint\":\"/a\",\"type\":\"sla_breach\",\"max_ms\":300,\"consecutive_days\":" + n
                + ",\"cooldown_days\":" + cooldown + "}]";
    }

    static String spike(int w, String pct, String minBase) {
        return "[{\"id\":\"2\",\"endpoint\":\"/a\",\"type\":\"pct_spike\",\"window_days\":" + w + ",\"increase_pct\":" + pct
                + ",\"min_baseline_ms\":" + minBase + "}]";
    }

    static String burn(int w, String max) {
        return "[{\"id\":\"3\",\"endpoint\":\"/a\",\"type\":\"error_budget_burn\",\"window_days\":" + w + ",\"max_avg_error_rate\":" + max + "}]";
    }

    static String vol(int w, int max) {
        return "[{\"id\":\"4\",\"endpoint\":\"/a\",\"type\":\"p95_volatility\",\"window_days\":" + w + ",\"max_range_ms\":" + max + "}]";
    }

    public static void main(String[] args) {
        System.out.println("sla_breach");
        slaTests();
        System.out.println("pct_spike");
        spikeTests();
        System.out.println("error_budget_burn");
        burnTests();
        System.out.println("p95_volatility");
        volTests();
        System.out.println("input handling / output");
        inputTests();
        System.out.println("\n" + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }

    static void slaTests() {
        check("fires on 2nd consecutive day over threshold",
                L("2026-09-03 1 /a sla_breach > 300ms (2d)"),
                run(p95Rows("/a", "1 180", "2 310", "3 325"), sla(2, 3)));

        check("single-day spike does not fire when 2 consecutive days needed",
                L(), run(p95Rows("/a", "1 180", "2 310", "3 200"), sla(2, 3)));

        check("value exactly equal to max_ms is NOT a breach",
                L(), run(p95Rows("/a", "1 300", "2 300", "3 300"), sla(2, 0)));

        check("long breach fires once, not every day",
                L("2026-09-02 1 /a sla_breach > 300ms (2d)"),
                run(p95Rows("/a", "1 310", "2 310", "3 310", "4 310", "5 310"), sla(2, 0)));

        check("a missing day breaks the streak",
                L(), run(p95Rows("/a", "1 310", "3 310"), sla(2, 0)));

        check("cooldown: re-fire exactly cooldown_days later is allowed",
                L("2026-09-02 1 /a sla_breach > 300ms (2d)", "2026-09-05 1 /a sla_breach > 300ms (2d)"),
                run(p95Rows("/a", "1 310", "2 310", "3 100", "4 310", "5 310"), sla(2, 3)));

        check("cooldown: re-fire one day too early is suppressed",
                L("2026-09-02 1 /a sla_breach > 300ms (2d)"),
                run(p95Rows("/a", "1 310", "2 310", "3 100", "4 310", "5 310"), sla(2, 4)));

        check("consecutive_days = 1 fires on first breaching day only",
                L("2026-09-02 1 /a sla_breach > 300ms (1d)"),
                run(p95Rows("/a", "1 100", "2 400", "3 400"), sla(1, 0)));

        check("suppressed-by-cooldown streak does not fire later while still in same breach",
                L("2026-09-02 1 /a sla_breach > 300ms (2d)"),
                run(p95Rows("/a", "1 310", "2 310", "3 100", "4 310", "5 310", "6 310", "7 310"), sla(2, 4)));

        check("missing day after breach resets streak so next breach can fire",
                L("2026-09-02 1 /a sla_breach > 300ms (2d)", "2026-09-05 1 /a sla_breach > 300ms (2d)"),
                run(p95Rows("/a", "1 310", "2 310", "4 310", "5 310"), sla(2, 0)));
    }

    static void spikeTests() {
        String base = "1 200", base2 = "2 200", base3 = "3 200", base4 = "4 200", base5 = "5 200";
        check("exactly +25% fires (>=)",
                L("2026-09-06 2 /a pct_spike >= 25% (5d)"),
                run(p95Rows("/a", base, base2, base3, base4, base5, "6 250"), spike(5, "25", "200")));

        check("just under +25% does not fire",
                L(), run(p95Rows("/a", base, base2, base3, base4, base5, "6 249.9"), spike(5, "25", "200")));

        check("baseline below min_baseline_ms never fires",
                L(), run(p95Rows("/a", "1 100", "2 100", "3 100", "4 100", "5 100", "6 500"), spike(5, "25", "200")));

        check("baseline exactly equal to min_baseline_ms is allowed",
                L("2026-09-06 2 /a pct_spike >= 25% (5d)"),
                run(p95Rows("/a", base, base2, base3, base4, base5, "6 300"), spike(5, "25", "200")));

        check("not enough history: only 5 days total with window 5 -> nothing",
                L(), run(p95Rows("/a", base, base2, base3, base4, "5 900"), spike(5, "25", "200")));

        check("today is excluded from the baseline",
                L("2026-09-05 2 /a pct_spike >= 25% (4d)"),
                run(p95Rows("/a", "1 200", "2 200", "3 200", "4 200", "5 300"), spike(4, "25", "200")));

        check("stays above for several days: fires only on first day",
                L("2026-09-06 2 /a pct_spike >= 25% (5d)"),
                run(p95Rows("/a", base, base2, base3, base4, base5, "6 300", "7 300"), spike(5, "25", "200")));

        check("condition clears and returns -> fires again",
                L("2026-09-06 2 /a pct_spike >= 25% (5d)", "2026-09-12 2 /a pct_spike >= 25% (5d)"),
                run(p95Rows("/a", base, base2, base3, base4, base5, "6 300", "7 200", "8 200", "9 200", "10 200", "11 200", "12 400"),
                        spike(5, "25", "200")));

        check("gap day inside the baseline window -> undefined, no fire",
                L(), run(p95Rows("/a", "1 200", "2 200", "4 200", "5 200", "6 900"), spike(5, "25", "200")));

        check("zero baseline and zero today does NOT false-fire",
                L(), run(p95Rows("/a", "1 0", "2 0", "3 0"), spike(2, "25", "0")));
    }

    static void burnTests() {
        check("average exactly equal to threshold does NOT fire (0.010+0.020)/2 = 0.015",
                L(), run(errRows("/a", "1 0.010", "2 0.020"), burn(2, "0.015")));

        check("float trap: 0.1+0.2 style sums are exact",
                L(), run(errRows("/a", "1 0.1", "2 0.2", "3 0.3"), burn(3, "0.2")));

        check("fires on first day mean crosses above",
                L("2026-09-03 3 /a error_budget_burn > 0.015 (3d)"),
                run(errRows("/a", "1 0.010", "2 0.010", "3 0.030"), burn(3, "0.015")));

        check("window is inclusive of today and fires first day the window is full",
                L("2026-09-02 3 /a error_budget_burn > 0.015 (2d)"),
                run(errRows("/a", "1 0.020", "2 0.020"), burn(2, "0.015")));

        check("no alert before the window is full even if values are huge",
                L(), run(errRows("/a", "1 0.5", "2 0.5"), burn(3, "0.015")));

        check("stays above: fires once; clears then crosses again: fires again",
                L("2026-09-02 3 /a error_budget_burn > 0.015 (2d)", "2026-09-06 3 /a error_budget_burn > 0.015 (2d)"),
                run(errRows("/a", "1 0.03", "2 0.03", "3 0.03", "4 0.001", "5 0.001", "6 0.05"), burn(2, "0.015")));

        check("window_days = 1 fires across gap when condition re-appears",
                L("2026-09-01 3 /a error_budget_burn > 0.015 (1d)", "2026-09-03 3 /a error_budget_burn > 0.015 (1d)"),
                run(errRows("/a", "1 0.05", "3 0.05"), burn(1, "0.015")));
    }

    static void volTests() {
        check("range exactly equal to max does NOT fire",
                L(), run(p95Rows("/a", "1 100", "2 220", "3 150", "4 160"), vol(4, 120)));

        check("range just above max fires on first full window",
                L("2026-09-04 4 /a p95_volatility > 120ms (4d)"),
                run(p95Rows("/a", "1 100", "2 221", "3 150", "4 160"), vol(4, 120)));

        check("fires only on the first day while volatility persists",
                L("2026-09-04 4 /a p95_volatility > 120ms (4d)"),
                run(p95Rows("/a", "1 100", "2 300", "3 100", "4 300", "5 100"), vol(4, 120)));

        check("old spike leaving the window clears it, a new one fires again",
                L("2026-09-04 4 /a p95_volatility > 120ms (4d)", "2026-09-10 4 /a p95_volatility > 120ms (4d)"),
                run(p95Rows("/a", "1 100", "2 300", "3 100", "4 100", "5 100", "6 100", "7 100", "8 100", "9 100", "10 400"), vol(4, 120)));

        check("gap in window -> undefined",
                L(), run(p95Rows("/a", "1 100", "2 400", "4 100", "5 100"), vol(4, 120)));
    }

    static void inputTests() {
        String sampleRules = "[{\"id\":\"1\",\"endpoint\":\"/a\",\"type\":\"sla_breach\",\"max_ms\":300,\"consecutive_days\":2,\"cooldown_days\":0}]";

        check("rows out of date order are sorted",
                L("2026-09-03 1 /a sla_breach > 300ms (2d)"),
                run(p95Rows("/a", "3 325", "1 180", "2 310"), sampleRules));

        check("endpoints are tracked independently",
                L("2026-09-02 1 /a sla_breach > 300ms (2d)"),
                run(p95Rows("/a", "1 310", "2 310") + p95Rows("/b", "1 100", "2 900"), sampleRules));

        check("interleaved endpoints do not break a streak",
                L("2026-09-02 1 /a sla_breach > 300ms (2d)"),
                run("2026-09-01,/a,310,0\n2026-09-01,/b,10,0\n2026-09-02,/b,10,0\n2026-09-02,/a,310,0\n", sampleRules));

        check("rule for an endpoint with no data -> no output, no crash",
                L(), run(p95Rows("/other", "1 999", "2 999"), sampleRules));

        check("empty telemetry (header only) -> no output",
                L(), run("", sampleRules));

        check("empty rules array -> no output",
                L(), run(p95Rows("/a", "1 999", "2 999"), "[]"));

        Alerts.Result r = runFull("date,endpoint,p95_ms,error_rate\n\n2026-09-01,/a,310,0\nnot,a,valid,row\n2026-09-02,/a,abc,0\n2026-13-45,/a,1,0\n2026-09-02,/a,-5,0\n2026-09-02,/a,310,0\n\n",
                sampleRules);
        check("blank / malformed / negative rows skipped, valid ones still used",
                L("2026-09-02 1 /a sla_breach > 300ms (2d)"), r.lines());
        check("malformed / negative rows produce 4 warnings", 4, r.warnings().size());

        Alerts.Result dup = runFull("date,endpoint,p95_ms,error_rate\n2026-09-01,/a,310,0\n2026-09-02,/a,100,0\n2026-09-02,/a,310,0\n", sampleRules);
        check("duplicate (endpoint,date): last row wins",
                L("2026-09-02 1 /a sla_breach > 300ms (2d)"), dup.lines());
        check("duplicate row produces a warning", true, dup.warnings().stream().anyMatch(w -> w.contains("duplicate")));

        check("CRLF line endings and UTF-8 BOM header are handled",
                L("2026-09-02 1 /a sla_breach > 300ms (2d)"),
                Alerts.run(Arrays.asList("\uFEFFdate,endpoint,p95_ms,error_rate", "2026-09-01,/a,310,0\r", "2026-09-02,/a,310,0\r"), sampleRules).lines());

        check("whitespace around fields is trimmed",
                L("2026-09-02 1 /a sla_breach > 300ms (2d)"),
                run(" 2026-09-01 , /a , 310 , 0 \n2026-09-02,/a,310,0\n", sampleRules));

        check("no header row at all is accepted",
                L("2026-09-02 1 /a sla_breach > 300ms (2d)"),
                Alerts.run(Arrays.asList("2026-09-01,/a,310,0", "2026-09-02,/a,310,0"), sampleRules).lines());

        check("header columns in a different order are mapped by name",
                L("2026-09-02 1 /a sla_breach > 300ms (2d)"),
                Alerts.run(Arrays.asList("endpoint,date,error_rate,p95_ms", "/a,2026-09-01,0,310", "/a,2026-09-02,0,310"), sampleRules).lines());

        Alerts.Result bad = runFull("date,endpoint,p95_ms,error_rate\n2026-09-01,/a,310,0\n2026-09-02,/a,310,0\n",
                "[{\"id\":\"9\",\"endpoint\":\"/a\",\"type\":\"nonsense\"},"
                        + "{\"id\":\"7\",\"endpoint\":\"/a\",\"type\":\"sla_breach\",\"max_ms\":-10,\"consecutive_days\":2},"
                        + "{\"id\":\"1\",\"endpoint\":\"/a\",\"type\":\"sla_breach\",\"max_ms\":300,\"consecutive_days\":2},"
                        + "{\"id\":\"8\",\"endpoint\":\"/a\",\"type\":\"p95_volatility\",\"window_days\":0,\"max_range_ms\":5}]");
        check("bad rules are skipped (unknown type, negative threshold, window 0); good rule still runs",
                L("2026-09-02 1 /a sla_breach > 300ms (2d)"), bad.lines());
        check("three bad rules -> three warnings", 3, bad.warnings().size());

        boolean threw = false;
        try { runFull("date,endpoint,p95_ms,error_rate\n", "{not json"); } catch (IllegalArgumentException e) { threw = true; }
        check("invalid JSON rules file -> clear error", true, threw);

        check("output sorted by date, then numeric rule id (2 before 10)",
                L("2026-09-02 2 /a sla_breach > 300ms (2d)", "2026-09-02 10 /a sla_breach > 300ms (2d)"),
                run(p95Rows("/a", "1 310", "2 310"),
                        "[{\"id\":\"10\",\"endpoint\":\"/a\",\"type\":\"sla_breach\",\"max_ms\":300,\"consecutive_days\":2},"
                                + "{\"id\":\"2\",\"endpoint\":\"/a\",\"type\":\"sla_breach\",\"max_ms\":300,\"consecutive_days\":2}]"));

        check("numeric (non-string) rule id is accepted; decimals formatted cleanly",
                L("2026-09-02 1 /a sla_breach > 300.5ms (2d)"),
                run(p95Rows("/a", "1 310", "2 310"),
                        "[{\"id\":1,\"endpoint\":\"/a\",\"type\":\"sla_breach\",\"max_ms\":300.50,\"consecutive_days\":2}]"));
    }
}
