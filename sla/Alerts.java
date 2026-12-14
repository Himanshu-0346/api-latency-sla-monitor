import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * API Latency SLA Monitor (Java 17+, zero external dependencies).
 * Run:  java Alerts.java sample/telemetry.csv sample/rules.json
 */
public class Alerts {

    record Row(LocalDate date, String endpoint, BigDecimal p95, BigDecimal errorRate) {}

    record Rule(
            String id,
            String endpoint,
            String type,
            int windowDays,          // consecutive_days for sla_breach; window_days for windowed rules
            int cooldownDays,        // sla_breach only (default 0)
            BigDecimal threshold,    // max_ms / increase_pct / max_avg_error_rate / max_range_ms
            BigDecimal minBaselineMs // pct_spike only (default 0)
    ) {}

    record Alert(LocalDate date, String ruleId, String endpoint, String message) {}

    record Result(List<String> lines, List<String> warnings) {}

    // ------------------------------------------------------------------ entry point

    public static void main(String[] args) {
        if (args.length != 2) {
            System.err.println("Usage: java Alerts.java <telemetry.csv> <rules.json>");
            System.exit(2);
        }
        try {
            List<String> csvLines = Files.readAllLines(Paths.get(args[0]), StandardCharsets.UTF_8);
            String rulesJson = Files.readString(Paths.get(args[1]), StandardCharsets.UTF_8);
            Result result = run(csvLines, rulesJson);
            for (String w : result.warnings()) {
                System.err.println("warning: " + w);
            }
            for (String line : result.lines()) {
                System.out.println(line);
            }
        } catch (IOException e) {
            System.err.println("error: cannot read file: " + e.getMessage());
            System.exit(2);
        } catch (IllegalArgumentException e) {
            System.err.println("error: " + e.getMessage());
            System.exit(2);
        }
    }

    // ------------------------------------------------------------------ core pipeline

    static Result run(List<String> csvLines, String rulesJson) {
        List<String> warnings = new ArrayList<>();

        // 1. Group CSV rows by endpoint, keeping each endpoint's rows sorted by date
        Map<String, TreeMap<LocalDate, Row>> byEndpoint = parseCsv(csvLines, warnings);

        // 2. Parse rules JSON into typed Rule objects
        List<Rule> rules = parseRules(rulesJson, warnings);

        // 3. Evaluate each rule independently against its endpoint's time series
        List<Alert> alerts = new ArrayList<>();
        for (Rule rule : rules) {
            TreeMap<LocalDate, Row> series = byEndpoint.get(rule.endpoint());
            if (series == null || series.isEmpty()) continue;

            switch (rule.type()) {
                case "sla_breach"        -> evalSlaBreach(rule, series, alerts);
                case "pct_spike"         -> evalPctSpike(rule, series, alerts);
                case "error_budget_burn" -> evalErrorBudgetBurn(rule, series, alerts);
                case "p95_volatility"    -> evalP95Volatility(rule, series, alerts);
            }
        }

        // 4. Sort output by date first, then rule id (numeric order if both are numbers)
        alerts.sort(Comparator.comparing(Alert::date)
                .thenComparing((a, b) -> compareIds(a.ruleId(), b.ruleId())));

        List<String> lines = new ArrayList<>();
        for (Alert a : alerts) {
            lines.add(a.date() + " " + a.ruleId() + " " + a.endpoint() + " " + a.message());
        }
        return new Result(lines, warnings);
    }

    // ------------------------------------------------------------------ rule evaluators

    static void evalSlaBreach(Rule rule, TreeMap<LocalDate, Row> series, List<Alert> out) {
        int streak = 0;
        LocalDate prevDate = null;
        LocalDate lastFired = null;

        for (Row row : series.values()) {
            // A missing calendar day breaks the consecutive-day streak
            if (prevDate != null && !row.date().equals(prevDate.plusDays(1))) {
                streak = 0;
            }
            prevDate = row.date();

            if (row.p95().compareTo(rule.threshold()) > 0) {
                streak++;
                // Fire only on the exact day streak reaches consecutive_days (not already in breach yesterday)
                if (streak == rule.windowDays()) {
                    boolean cooldownOk = (lastFired == null)
                            || ChronoUnit.DAYS.between(lastFired, row.date()) >= rule.cooldownDays();
                    if (cooldownOk) {
                        lastFired = row.date();
                        out.add(new Alert(row.date(), rule.id(), rule.endpoint(),
                                "sla_breach > " + formatNumber(rule.threshold()) + "ms (" + rule.windowDays() + "d)"));
                    }
                }
            } else {
                streak = 0;
            }
        }
    }

    static void evalPctSpike(Rule rule, TreeMap<LocalDate, Row> series, List<Alert> out) {
        int n = rule.windowDays();
        BigDecimal pct = rule.threshold();
        BigDecimal hundred = BigDecimal.valueOf(100);
        BigDecimal bn = BigDecimal.valueOf(n);
        LocalDate lastTrueDate = null;

        for (Row today : series.values()) {
            // Baseline window is the n calendar days BEFORE today (excluding today)
            List<Row> baseline = getWindow(series, today.date().minusDays(1), n);
            if (baseline == null) continue;

            BigDecimal sum = BigDecimal.ZERO;
            for (Row r : baseline) sum = sum.add(r.p95());

            // Check baseline mean >= min_baseline_ms  (written without division as: sum >= min * n)
            if (sum.compareTo(rule.minBaselineMs().multiply(bn)) < 0) continue;

            // Avoid false 0 -> 0 spike if baseline is 0 and today is 0
            if (sum.signum() == 0 && today.p95().signum() == 0 && pct.signum() > 0) continue;

            // Check today >= (sum / n) * (1 + pct / 100)  <=>  today * n * 100 >= sum * (100 + pct)
            BigDecimal lhs = today.p95().multiply(bn).multiply(hundred);
            BigDecimal rhs = sum.multiply(hundred.add(pct));
            if (lhs.compareTo(rhs) >= 0) {
                // Rising-edge: fire only if condition was NOT true yesterday
                if (!today.date().minusDays(1).equals(lastTrueDate)) {
                    out.add(new Alert(today.date(), rule.id(), rule.endpoint(),
                            "pct_spike >= " + formatNumber(pct) + "% (" + n + "d)"));
                }
                lastTrueDate = today.date();
            }
        }
    }

    static void evalErrorBudgetBurn(Rule rule, TreeMap<LocalDate, Row> series, List<Alert> out) {
        int n = rule.windowDays();
        BigDecimal maxAvg = rule.threshold();
        BigDecimal maxSum = maxAvg.multiply(BigDecimal.valueOf(n));
        LocalDate lastTrueDate = null;

        for (LocalDate d : series.keySet()) {
            List<Row> win = getWindow(series, d, n); // inclusive of today
            if (win == null) continue;

            BigDecimal sum = BigDecimal.ZERO;
            for (Row r : win) sum = sum.add(r.errorRate());

            // Check mean > maxAvg  <=>  sum > maxAvg * n (avoids repeating-decimal division)
            if (sum.compareTo(maxSum) > 0) {
                if (!d.minusDays(1).equals(lastTrueDate)) {
                    out.add(new Alert(d, rule.id(), rule.endpoint(),
                            "error_budget_burn > " + formatNumber(maxAvg) + " (" + n + "d)"));
                }
                lastTrueDate = d;
            }
        }
    }

    static void evalP95Volatility(Rule rule, TreeMap<LocalDate, Row> series, List<Alert> out) {
        int n = rule.windowDays();
        BigDecimal maxRange = rule.threshold();
        LocalDate lastTrueDate = null;

        for (LocalDate d : series.keySet()) {
            List<Row> win = getWindow(series, d, n); // inclusive of today
            if (win == null) continue;

            BigDecimal min = win.get(0).p95();
            BigDecimal max = min;
            for (Row r : win) {
                min = min.min(r.p95());
                max = max.max(r.p95());
            }

            if (max.subtract(min).compareTo(maxRange) > 0) {
                if (!d.minusDays(1).equals(lastTrueDate)) {
                    out.add(new Alert(d, rule.id(), rule.endpoint(),
                            "p95_volatility > " + formatNumber(maxRange) + "ms (" + n + "d)"));
                }
                lastTrueDate = d;
            }
        }
    }

    /** Returns the n consecutive calendar days ending at endDate, or null if any day is missing. */
    private static List<Row> getWindow(TreeMap<LocalDate, Row> series, LocalDate endDate, int n) {
        List<Row> window = new ArrayList<>(n);
        for (int k = 0; k < n; k++) {
            Row row = series.get(endDate.minusDays(k));
            if (row == null) return null;
            window.add(row);
        }
        return window;
    }

    // ------------------------------------------------------------------ formatting & sorting helpers

    static int compareIds(String a, String b) {
        try {
            return new BigDecimal(a).compareTo(new BigDecimal(b));
        } catch (NumberFormatException e) {
            return a.compareTo(b);
        }
    }

    private static String formatNumber(BigDecimal val) {
        BigDecimal clean = val.stripTrailingZeros();
        return (clean.scale() < 0 ? clean.setScale(0) : clean).toPlainString();
    }

    // ------------------------------------------------------------------ CSV parser

    static Map<String, TreeMap<LocalDate, Row>> parseCsv(List<String> lines, List<String> warnings) {
        Map<String, TreeMap<LocalDate, Row>> data = new HashMap<>();
        int dateCol = 0, epCol = 1, p95Col = 2, errCol = 3;
        boolean checkedHeader = false;

        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (i == 0 && line.startsWith("\uFEFF")) line = line.substring(1); // strip UTF-8 BOM
            if (line.isBlank()) continue;

            String[] cols = line.split(",", -1);
            for (int c = 0; c < cols.length; c++) cols[c] = cols[c].trim();

            if (!checkedHeader) {
                checkedHeader = true;
                List<String> lower = new ArrayList<>();
                for (String col : cols) lower.add(col.toLowerCase());
                if (lower.contains("date") || lower.contains("endpoint")) {
                    if (lower.contains("date") && lower.contains("endpoint")
                            && lower.contains("p95_ms") && lower.contains("error_rate")) {
                        dateCol = lower.indexOf("date");
                        epCol   = lower.indexOf("endpoint");
                        p95Col  = lower.indexOf("p95_ms");
                        errCol  = lower.indexOf("error_rate");
                    } else {
                        warnings.add("line " + (i + 1) + ": unrecognised header, using default column order");
                    }
                    continue;
                }
            }

            try {
                int minCols = Math.max(Math.max(dateCol, epCol), Math.max(p95Col, errCol)) + 1;
                if (cols.length < minCols) throw new IllegalArgumentException("too few columns");

                LocalDate date = LocalDate.parse(cols[dateCol]);
                String endpoint = cols[epCol];
                if (endpoint.isEmpty()) throw new IllegalArgumentException("empty endpoint");

                BigDecimal p95 = new BigDecimal(cols[p95Col]);
                BigDecimal err = new BigDecimal(cols[errCol]);
                if (p95.signum() < 0 || err.signum() < 0) throw new IllegalArgumentException("negative metric");

                TreeMap<LocalDate, Row> series = data.computeIfAbsent(endpoint, k -> new TreeMap<>());
                if (series.containsKey(date)) {
                    warnings.add("line " + (i + 1) + ": duplicate row for " + endpoint + " on " + date + ", last one wins");
                }
                series.put(date, new Row(date, endpoint, p95, err));
            } catch (RuntimeException e) {
                warnings.add("line " + (i + 1) + ": skipped bad row (" + e.getMessage() + ")");
            }
        }
        return data;
    }

    // ------------------------------------------------------------------ Rules JSON parser

    static List<Rule> parseRules(String json, List<String> warnings) {
        Object parsed;
        try {
            parsed = new SimpleJson(json).parse();
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("rules file is not valid JSON: " + e.getMessage());
        }
        if (!(parsed instanceof List<?> rawList)) {
            throw new IllegalArgumentException("rules file must be a JSON array");
        }

        List<Rule> rules = new ArrayList<>();
        for (int idx = 0; idx < rawList.size(); idx++) {
            try {
                if (!(rawList.get(idx) instanceof Map<?, ?> rawMap)) {
                    throw new IllegalArgumentException("rule is not an object");
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> m = (Map<String, Object>) rawMap;

                String id       = requireText(m, "id");
                String endpoint = requireText(m, "endpoint");
                String type     = requireText(m, "type");

                Rule rule = switch (type) {
                    case "sla_breach" -> new Rule(
                            id, endpoint, type,
                            requireInt(m, "consecutive_days", 1),
                            m.containsKey("cooldown_days") ? requireInt(m, "cooldown_days", 0) : 0,
                            requireNonNegNum(m, "max_ms"),
                            BigDecimal.ZERO);
                    case "pct_spike" -> new Rule(
                            id, endpoint, type,
                            requireInt(m, "window_days", 1),
                            0,
                            requireNonNegNum(m, "increase_pct"),
                            m.containsKey("min_baseline_ms") ? requireNonNegNum(m, "min_baseline_ms") : BigDecimal.ZERO);
                    case "error_budget_burn" -> new Rule(
                            id, endpoint, type,
                            requireInt(m, "window_days", 1),
                            0,
                            requireNonNegNum(m, "max_avg_error_rate"),
                            BigDecimal.ZERO);
                    case "p95_volatility" -> new Rule(
                            id, endpoint, type,
                            requireInt(m, "window_days", 1),
                            0,
                            requireNonNegNum(m, "max_range_ms"),
                            BigDecimal.ZERO);
                    default -> throw new IllegalArgumentException("unknown rule type '" + type + "'");
                };
                rules.add(rule);
            } catch (RuntimeException e) {
                warnings.add("rule #" + (idx + 1) + " skipped: " + e.getMessage());
            }
        }
        return rules;
    }

    private static String requireText(Map<String, Object> m, String key) {
        Object val = m.get(key);
        if (val == null) throw new IllegalArgumentException("missing '" + key + "'");
        String text = (val instanceof BigDecimal b) ? formatNumber(b) : val.toString();
        if (text.isBlank()) throw new IllegalArgumentException("empty '" + key + "'");
        return text;
    }

    private static BigDecimal requireNonNegNum(Map<String, Object> m, String key) {
        Object val = m.get(key);
        if (val == null) throw new IllegalArgumentException("missing '" + key + "'");
        try {
            BigDecimal num = (val instanceof BigDecimal b) ? b : new BigDecimal(val.toString().trim());
            if (num.signum() < 0) throw new IllegalArgumentException("'" + key + "' must not be negative");
            return num;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("'" + key + "' is not a number");
        }
    }

    private static int requireInt(Map<String, Object> m, String key, int minValue) {
        try {
            int val = requireNonNegNum(m, key).intValueExact();
            if (val < minValue) throw new IllegalArgumentException("'" + key + "' must be >= " + minValue);
            return val;
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("'" + key + "' must be a whole number");
        }
    }

    // ------------------------------------------------------------------ minimal JSON parser
    // Java has no built-in JSON parser; this keeps the tool dependency-free (single command).

    static final class SimpleJson {
        private final String input;
        private int pos = 0;

        SimpleJson(String input) { this.input = input; }

        Object parse() {
            skipWhitespace();
            Object value = readValue();
            skipWhitespace();
            if (pos != input.length()) throw error("unexpected trailing data");
            return value;
        }

        private RuntimeException error(String msg) {
            return new IllegalArgumentException(msg + " at position " + pos);
        }

        private void skipWhitespace() {
            while (pos < input.length() && (Character.isWhitespace(input.charAt(pos)) || input.charAt(pos) == '\uFEFF')) {
                pos++;
            }
        }

        private Object readValue() {
            if (pos >= input.length()) throw error("unexpected end of JSON");
            char c = input.charAt(pos);
            if (c == '{') return readObject();
            if (c == '[') return readArray();
            if (c == '"') return readString();
            if (input.startsWith("true", pos))  { pos += 4; return Boolean.TRUE; }
            if (input.startsWith("false", pos)) { pos += 5; return Boolean.FALSE; }
            if (input.startsWith("null", pos))  { pos += 4; return null; }
            return readNumber();
        }

        private Map<String, Object> readObject() {
            Map<String, Object> map = new LinkedHashMap<>();
            pos++; // skip '{'
            skipWhitespace();
            if (pos < input.length() && input.charAt(pos) == '}') { pos++; return map; }
            while (true) {
                skipWhitespace();
                if (pos >= input.length() || input.charAt(pos) != '"') throw error("expected string key");
                String key = readString();
                skipWhitespace();
                if (pos >= input.length() || input.charAt(pos) != ':') throw error("expected ':'");
                pos++;
                skipWhitespace();
                map.put(key, readValue());
                skipWhitespace();
                if (pos >= input.length()) throw error("unclosed object");
                char sep = input.charAt(pos++);
                if (sep == '}') return map;
                if (sep != ',') throw error("expected ',' or '}'");
            }
        }

        private List<Object> readArray() {
            List<Object> list = new ArrayList<>();
            pos++; // skip '['
            skipWhitespace();
            if (pos < input.length() && input.charAt(pos) == ']') { pos++; return list; }
            while (true) {
                skipWhitespace();
                list.add(readValue());
                skipWhitespace();
                if (pos >= input.length()) throw error("unclosed array");
                char sep = input.charAt(pos++);
                if (sep == ']') return list;
                if (sep != ',') throw error("expected ',' or ']'");
            }
        }

        private String readString() {
            StringBuilder sb = new StringBuilder();
            pos++; // skip opening '"'
            while (pos < input.length()) {
                char c = input.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c != '\\') { sb.append(c); continue; }
                if (pos >= input.length()) throw error("incomplete escape");
                char esc = input.charAt(pos++);
                switch (esc) {
                    case '"', '\\', '/' -> sb.append(esc);
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'u' -> {
                        if (pos + 4 > input.length()) throw error("bad unicode escape");
                        sb.append((char) Integer.parseInt(input.substring(pos, pos + 4), 16));
                        pos += 4;
                    }
                    default -> throw error("bad escape '\\" + esc + "'");
                }
            }
            throw error("unterminated string");
        }

        private BigDecimal readNumber() {
            int start = pos;
            while (pos < input.length() && "+-0123456789.eE".indexOf(input.charAt(pos)) >= 0) pos++;
            if (start == pos) throw error("unexpected character '" + input.charAt(pos) + "'");
            try {
                return new BigDecimal(input.substring(start, pos));
            } catch (NumberFormatException e) {
                pos = start;
                throw error("invalid number");
            }
        }
    }
}
