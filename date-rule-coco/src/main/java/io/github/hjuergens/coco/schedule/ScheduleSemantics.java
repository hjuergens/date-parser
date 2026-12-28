package io.github.hjuergens.coco.schedule;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.Period;
import java.time.temporal.JulianFields;
import java.time.temporal.Temporal;
import java.time.temporal.TemporalAdjusters;
import java.time.temporal.TemporalAmount;
import java.time.temporal.TemporalUnit;
import java.time.temporal.UnsupportedTemporalTypeException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.ibm.icu.util.Calendar;
import com.ibm.icu.util.HebrewCalendar;
import com.nlf.calendar.Lunar;
import com.nlf.calendar.Solar;

/**
 * Semantics of the shared "schedule" example. A parsed schedule is a {@link Rule}: a function of the base date,
 * the market and the named events, all only known when the rule is evaluated.
 */
public final class ScheduleSemantics {

    private ScheduleSemantics() {
    }

    /** a market answers questions about days; the meaning of the rules doesn't depend on it */
    public interface Market {

        boolean isBusinessDay(LocalDate date);

        /** the FX spot date: T+1, T+0 or T+2 by the pair, see spotLag */
        default LocalDate spot(LocalDate trade, String pair) {
            return plusBusinessDays(trade, spotLag(pair), this);
        }
    }

    /**
     * the business days from trade to spot: 1 for USD against CAD, KZT, PHP, RUB, TRY or UZS, 0 against AZN, KGS, MDL,
     * MNT or UAH, otherwise 2 (also without pair; a cross takes T+2)
     */
    public static int spotLag(String pair) {
        if (pair != null && pair.matches("USD(CAD|KZT|PHP|RUB|TRY|UZS)|(CAD|KZT|PHP|RUB|TRY|UZS)USD")) {
            return 1;
        }
        return pair != null && pair.matches("USD(AZN|KGS|MDL|MNT|UAH)|(AZN|KGS|MDL|MNT|UAH)USD") ? 0 : 2;
    }

    /** the default market: Monday to Friday, no holidays */
    public static final Market WEEKENDS = date -> date.getDayOfWeek().getValue() < 6;

    /** Monday to Friday except the given holidays */
    public static Market withHolidays(Set<LocalDate> holidays) {
        return date -> WEEKENDS.isBusinessDay(date) && !holidays.contains(date);
    }

    /**
     * Monday to Friday except the dates the rule yields; the rule is evaluated with the first of January of a year as
     * base date, for the year before and after as well (an observed holiday can fall into the neighbouring year);
     * the years are cached, safe for concurrent use
     */
    public static Market withHolidayRules(Rule rule) {
        Map<Integer, List<LocalDate>> years = new java.util.concurrent.ConcurrentHashMap<>();
        return date -> {
            if (!WEEKENDS.isBusinessDay(date)) {
                return false;
            }
            for (int year = date.getYear() - 1; year <= date.getYear() + 1; year++) {
                if (years.computeIfAbsent(year, y -> rule.evaluate(new Context(LocalDate.of(y, 1, 1), null)))
                        .contains(date)) {
                    return false;
                }
            }
            return true;
        };
    }

    /**
     * what a rule is evaluated against: the base date (only needed for T), the market (default: weekends only) and
     * the named events; bindings are the values values() chose for the nodes with several values (events, series,
     * combinations, dates in year), in the order the evaluation reaches them, counted by cursor; limit is how many
     * elements an open series yields, set by a pick (null elsewhere); fixing is the fixing calendar (F, FD, FIX; default:
     * Monday to Friday)
     */
    public record Context(LocalDate base, Market market, Map<String, Rule> events, Market fixing, List<LocalDate> bindings,
                          int[] cursor, Integer limit) {
        public Context {
            market = market == null ? WEEKENDS : market;
            events = events == null ? Map.of() : events;
            fixing = fixing == null ? WEEKENDS : fixing;
            bindings = bindings == null ? List.of() : bindings;
        }

        public Context(LocalDate base, Market market) {
            this(base, market, null, null, null, null, null);
        }

        public Context(LocalDate base, Market market, Map<String, Rule> events) {
            this(base, market, events, null, null, null, null);
        }

        public Context(LocalDate base, Market market, Map<String, Rule> events, Market fixing) {
            this(base, market, events, fixing, null, null, null);
        }
    }

    /** a date, as soon as base date and market are known */
    public interface Expr {
        LocalDate at(Context context);
    }

    /** a parsed schedule */
    public interface Rule {
        List<LocalDate> evaluate(Context context);
    }

    public static Expr literal(LocalDate date) {
        return context -> date;
    }

    /** T: the base date of the evaluation */
    public static final Expr BASE = context -> {
        if (context.base() == null) {
            throw new IllegalStateException("no base date");
        }
        return context.base();
    };

    public static Expr plus(Expr expr, TemporalAmount amount) {
        return context -> plus(expr.at(context), amount, 1, context.market(), context.fixing());
    }

    public static Expr minus(Expr expr, TemporalAmount amount) {
        return context -> plus(expr.at(context), amount, -1, context.market(), context.fixing());
    }

    public static Expr nextImm(Expr expr) {
        return context -> nextImm(expr.at(context));
    }

    public static Expr spot(Expr expr, String pair) {
        return context -> context.market().spot(expr.at(context), pair);
    }

    /** &gt; FIX [PAIR]: the fixing date of a value date, the spot lag of the pair before it in fixing days */
    public static Expr fix(Expr expr, String pair) {
        return context -> plusBusinessDays(expr.at(context), -spotLag(pair), context.fixing());
    }

    /**
     * thrown by a date with several values (an event, a series, a lunar date that falls twice) that is not bound to one of them yet; values() catches
     * it and evaluates the expression once per date of {@code dates}
     */
    private static final class Unbound extends RuntimeException {
        private final java.util.function.Function<Context, List<LocalDate>> dates;

        private Unbound(java.util.function.Function<Context, List<LocalDate>> dates) {
            super("unbound", null, false, false);
            this.dates = dates;
        }
    }

    /** the value of the next node with several values in this evaluation: bound by values(), or Unbound */
    private static LocalDate take(Context context, java.util.function.Function<Context, List<LocalDate>> dates) {
        int[] cursor = context.cursor();
        if (cursor != null && cursor[0] < context.bindings().size()) {
            return context.bindings().get(cursor[0]++);
        }
        throw new Unbound(dates);
    }

    /** @NAME: one occurrence of the event, bound by values() */
    public static Expr event(String name) {
        return context -> take(context, c -> occurrences(name, BASE.at(c).getYear(), c));
    }

    /**
     * A &amp; B ({@code include}), A \ B: the dates of A with or without those of the operand (a date, a series or a set
     * of dates), sorted and without duplicates; one value at a time, so the shifts after it apply to each
     */
    public static Expr combined(Expr left, boolean include, List<Expr> operand) {
        List<Expr> copy = List.copyOf(operand);
        return context -> take(context, c -> {
            java.util.TreeSet<LocalDate> dates = new java.util.TreeSet<>();
            values(left, c).stream().filter(Objects::nonNull).forEach(dates::add);
            List<LocalDate> right = copy.stream().flatMap(expr -> values(expr, c).stream()).filter(Objects::nonNull).toList();
            if (include) {
                dates.addAll(right);
            } else {
                dates.removeAll(right);
            }
            return List.copyOf(dates);
        });
    }

    /**
     * 5TH ...: the count-th date of the item strictly after T, in the order the item yields them; 2ND LAST ...
     * ({@code fromEnd}): counted from the last one. An open series grows until there are enough dates, up to 10000
     * elements
     */
    public static Expr pick(int count, boolean fromEnd, Expr item) {
        return context -> {
            if (count < 1) {
                throw new IllegalArgumentException("count must be positive: " + count);
            }
            LocalDate base = BASE.at(context);
            for (Integer limit : fromEnd ? new Integer[] {null} : new Integer[] {16, 256, 4096, 10000}) {
                List<LocalDate> hits = values(item, new Context(context.base(), context.market(), context.events(),
                        context.fixing(), null, null, limit)).stream().filter(date -> date != null && date.isAfter(base)).toList();
                if (hits.size() >= count) {
                    return fromEnd ? hits.get(hits.size() - count) : hits.get(count - 1);
                }
            }
            throw new IllegalArgumentException("no " + count + ". date after " + base);
        };
    }

    /** &gt; {1 FEB, 1 MAY}: the dates of the set in the year of the date, sorted; one value at a time */
    public static Expr datesInYear(Expr expr, List<Annual> annuals) {
        List<Annual> copy = List.copyOf(annuals);
        return context -> {
            LocalDate date = expr.at(context);
            return take(context, c -> copy.stream().map(annual -> annual.in(date.getYear())).distinct().sorted().toList());
        };
    }

    /**
     * [first : step : last]: one element of the series, bound by values(), so the shifts after it apply to each;
     * {@code startOut} and {@code endOut} leave an endpoint out (]a : b], [a : b[), a null step is every day; a null last
     * is an open series [first : step : ], only under a pick, which sets how many elements it yields
     */
    public static Expr series(Expr first, TemporalAmount step, Expr last, boolean startOut, boolean endOut) {
        return series(first, step, null, last, startOut, endOut);
    }

    /** ... stepping by the market stepMarket gives, if any: [a : 1B ON cal : b] in rule files */
    public static Expr series(Expr first, TemporalAmount step, java.util.function.Function<Context, Market> stepMarket,
                              Expr last, boolean startOut, boolean endOut) {
        TemporalAmount every = step == null ? Period.ofDays(1) : step;
        int sign = signum(every);
        if (sign == 0) {
            throw new IllegalArgumentException("step must not be zero: " + every);
        }
        if (last == null && endOut) {
            throw new IllegalArgumentException("an open series ends with ]");
        }
        if (last == null && sign < 0) {
            throw new IllegalArgumentException("an open series needs a positive step");
        }
        return context -> take(context, c -> {
            Context s = stepMarket == null ? c
                    : new Context(c.base(), stepMarket.apply(c), c.events(), c.fixing(), c.bindings(), c.cursor(), c.limit());
            if (last != null) {   // one range per occurrence: [@E - 3D : @E + 1D]
                List<LocalDate> firsts = values(first, c), lasts = values(last, c);
                if (firsts.size() > 1 && firsts.size() == lasts.size()) {
                    java.util.TreeSet<LocalDate> dates = new java.util.TreeSet<>();
                    for (int i = 0; i < firsts.size(); i++) {
                        LocalDate a = firsts.get(i), b = lasts.get(i);
                        range(a, every, b, s).stream()
                                .filter(date -> !outside(date, a, b, startOut, endOut, sign))
                                .forEach(dates::add);
                    }
                    return List.copyOf(dates);
                }
            }
            LocalDate start = single(first, c);
            if (last == null) {
                if (c.limit() == null) {
                    throw new IllegalArgumentException("an open series needs a pick in front of the item");
                }
                List<LocalDate> dates = new ArrayList<>();
                for (int k = 0; k < c.limit(); k++) {
                    LocalDate date = nth(start, every, k, s);
                    if (!(startOut && !date.isAfter(start))) {
                        dates.add(date);
                    }
                }
                return dates;
            }
            LocalDate end = single(last, c);
            return range(start, every, end, s).stream()
                    .filter(date -> !outside(date, start, end, startOut, endOut, sign)).toList();
        });
    }

    /** the dates of the event in the year: its rule evaluated with the first of January as base date */
    private static List<LocalDate> occurrences(String name, int year, Context context) {
        Rule rule = context.events().get(name);
        if (rule == null) {
            throw new IllegalArgumentException("no event " + name);
        }
        return rule.evaluate(new Context(LocalDate.of(year, 1, 1), context.market(), context.events(), context.fixing())).stream()
                .filter(date -> date.getYear() == year).sorted().toList();
    }

    /**
     * the dates of an expression: one, or one per combination of the values of its nodes with several values (an event's
     * occurrences in the base year, a series' elements, ...), bound one after the other
     */
    private static List<LocalDate> values(Expr expr, Context context) {
        return values(expr, context, List.of());
    }

    private static List<LocalDate> values(Expr expr, Context context, List<LocalDate> bindings) {
        try {
            return Collections.singletonList(expr.at(new Context(context.base(), context.market(), context.events(),
                    context.fixing(), bindings, new int[1], context.limit())));
        } catch (Unbound unbound) {
            List<LocalDate> dates = new ArrayList<>();
            for (LocalDate date : unbound.dates.apply(context)) {
                List<LocalDate> more = new ArrayList<>(bindings);
                more.add(date);
                dates.addAll(values(expr, context, more));
            }
            return dates;
        }
    }

    /** the date of an expression that must have exactly one, such as the end of a range */
    private static LocalDate single(Expr expr, Context context) {
        List<LocalDate> dates = values(expr, context);
        if (dates.size() != 1) {
            throw new IllegalArgumentException(dates.size() + " dates where one is needed");
        }
        return dates.get(0);
    }

    /** a date that recurs every year, such as the third Monday of January */
    public interface Annual {
        LocalDate in(int year);
    }

    /** a day of a lunar month: one date where one is needed (a set of dates), else every date in the year (all) */
    private record LunarAnnual(int day, String month) implements Annual {
        public LocalDate in(int year) {
            return lunar(day, month, year);
        }

        List<LocalDate> all(int year) {
            return lunarDates(day, month, year);
        }

        /** the nearest occurrence strictly after (direction 1) or before (-1) the date: a year can have two or none */
        LocalDate nearest(LocalDate date, int direction) {
            for (int i = 0; i <= LUNAR_SEARCH_YEARS; i++) {
                List<LocalDate> found = lunarHits(day, month, date.getYear() + i * direction).stream()
                        .filter(hit -> Integer.signum(hit.compareTo(date)) == direction).toList();
                if (!found.isEmpty()) {
                    return found.get(direction > 0 ? 0 : found.size() - 1);
                }
            }
            throw new java.time.DateTimeException("no " + day + " " + month + (direction > 0 ? " after " : " before ") + date);
        }
    }

    /** whether an annual date is a day of a lunar month, which can fall twice in a Gregorian year */
    public static boolean isLunar(Annual annual) {
        return annual instanceof LunarAnnual;
    }

    /** an annual date in the year of the base date; a lunar date that falls twice in it gives both, one at a time */
    public static Expr inYear(Annual annual) {
        if (annual instanceof LunarAnnual lunar) {
            return context -> take(context, c -> lunar.all(BASE.at(c).getYear()));
        }
        return context -> annual.in(BASE.at(context).getYear());
    }

    /** day of month, e.g. 4 JUL, or of a lunar month, e.g. 1 SHAWWAL */
    public static Annual monthDay(int day, String month) {
        if (!MONTHS.contains(month)) {
            return new LunarAnnual(day, month);
        }
        return year -> LocalDate.of(year, month(month), day);
    }

    /** 1 Muharram 1343, where the official Umm al-Qura table of hijridate starts */
    private static final LocalDate UMM_AL_QURA_START = LocalDate.of(1924, 8, 1);

    /**
     * the first day (epoch day) of every month of the official Umm al-Qura table, 1343 to 1500 AH, and the day after
     * the last; the JDK's own table differs in some months (Shawwal 1451 has 29 days, not 30). The digits are the month
     * lengths minus 28, printed by date-rule-flex-bison/scripts/umm_al_qura.py, eight years per line.
     */
    private static final long[] UMM_AL_QURA;

    static {
        String lengths = String.join("",
                "212212220222112121212121212131202212112212211221112212212211212121221130212121222032121211212212",
                "212121112212212121212121212212122112121212212121212121212212112121221121212121212122221211211221",
                "222121121121212121212122212121212121212121212121212121212122212121202221212121212122212121212121",
                "212121212121212121212122212121221221212121212121212112121222121212112122121212121212212121221122",
                "212121211221121122212121211212122122212121212121121212121212212121212121212212112121212212211212",
                "121221212121212121212121212211212221221121212122112121212122122121212121212121212122212121221211",
                "212121212122112121212122212111212122212121211221212212112121212221211212121221212121212121221212",
                "121212121221221211212122121212112121222121211212122212121121122122212112112212212121212121212212",
                "121212121212212121211212212212121121212221212112121221221211211221222121121122122122112112122212",
                "121211212212212121211212212122121211212122212121121212212212121121222212112111222212211211122212",
                "212121121212212212112121212212122121121212212212112121221221211211222122121121122122122112121212",
                "122121212112122212121211212212212121121212212211212121212212121212121212212211212112212221121121",
                "212221212112121222121211212122122121121212122121212121212122121221121212122212112112122212211211",
                "212221212121121221221212112121221221212112121221221211212121222121121212122211212121122212121212",
                "112212122121211212122212121121122122212112112212221211211221221212121122121221212121212121212212",
                "121121221221212112121222121211211222212121121212212212112121212212121212112212212211211221212221",
                "121121221221212121121221212212112121221221211212121222121121121222122112112122122211211212212212",
                "121121212212122112121212122122121121212212212112112212221211211221221221121122121222112121212122",
                "121212112122122121211212122212121121212212212112121212212122112121212212211212112212221121121212",
                "221212112121222121211212122122112121212122121212121212121221221121121222");
        UMM_AL_QURA = new long[lengths.length() + 1];
        UMM_AL_QURA[0] = UMM_AL_QURA_START.toEpochDay();
        for (int i = 0; i < lengths.length(); i++) {
            UMM_AL_QURA[i + 1] = UMM_AL_QURA[i] + 28 + lengths.charAt(i) - '0';
        }
    }

    /** the Hijri month (1 to 12) and day of the date in the official Umm al-Qura table; an error outside 1343 to 1500 AH */
    public static int[] hijri(LocalDate date) {
        int i = Arrays.binarySearch(UMM_AL_QURA, date.toEpochDay());
        i = i < 0 ? -i - 2 : i;
        if (i < 0 || i >= UMM_AL_QURA.length - 1) {
            throw new java.time.DateTimeException("no Umm al-Qura date for " + date);
        }
        return new int[] { i % 12 + 1, (int) (date.toEpochDay() - UMM_AL_QURA[i]) + 1 };
    }

    /** "day month year" -> the dates lunar() found: the search converts every day of the year, so it runs once */
    private static final Map<String, List<LocalDate>> LUNAR_DATES = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * the day of a Hijri (Umm al-Qura), Hebrew or Chinese month in the Gregorian year, where one date is needed (a
     * set of dates); an error if it occurs twice or not at all
     */
    private static LocalDate lunar(int day, String month, int year) {
        List<LocalDate> hits = lunarDates(day, month, year);
        if (hits.size() != 1) {
            throw new java.time.DateTimeException(day + " " + month + " occurs " + hits.size() + " times in " + year);
        }
        return hits.get(0);
    }

    /**
     * the days of a Hijri, Hebrew or Chinese month in the Gregorian year: one, or two when the lunar year is shorter than
     * the Gregorian one (1 RAMADAN in 2030: 5 January and 26 December); an error if there is none
     */
    private static List<LocalDate> lunarDates(int day, String month, int year) {
        List<LocalDate> hits = lunarHits(day, month, year);
        if (hits.isEmpty()) {
            throw new java.time.DateTimeException(day + " " + month + " occurs 0 times in " + year);
        }
        return hits;
    }

    /** as lunarDates, but empty if there is none */
    private static List<LocalDate> lunarHits(int day, String month, int year) {
        return LUNAR_DATES.computeIfAbsent(day + " " + month + " " + year, key -> {
            Calendar hebrew = new HebrewCalendar();
            List<LocalDate> found = new ArrayList<>();
            for (LocalDate date = LocalDate.of(year, 1, 1); date.getYear() == year; date = date.plusDays(1)) {
                if (lunarMonth(date, month, hebrew).equals(month) && dayOfMonth(date, month, hebrew) == day) {
                    found.add(date);
                }
            }
            return List.copyOf(found);
        });
    }

    // ICU's Hebrew months start with Tishri; ADAR_1 (5) only exists in a leap year, where ADAR (6) is Adar II
    private static final List<String> ICU_HEBREW = List.of("TISHRI", "HESHVAN", "KISLEV", "TEVET", "SHEVAT", "ADAR", "ADAR",
            "NISAN", "IYAR", "SIVAN", "TAMMUZ", "AV", "ELUL");

    /** the name of the month of the date in the calendar of the given month name; "" for a Chinese leap month */
    private static String lunarMonth(LocalDate date, String like, Calendar hebrew) {
        if (HIJRI.contains(like)) {
            return HIJRI.get(hijri(date)[0] - 1);
        }
        if (CHINESE.contains(like)) {
            int month = chinese(date).getMonth();   // negative for a leap month
            return month > 0 ? CHINESE.get(month - 1) : "";
        }
        hebrew.clear();
        hebrew.set(Calendar.JULIAN_DAY, (int) date.getLong(JulianFields.JULIAN_DAY));
        int month = hebrew.get(Calendar.MONTH);
        boolean leap = (7 * hebrew.get(Calendar.EXTENDED_YEAR) + 1) % 19 < 7;
        return month == 6 && leap ? "ADARII" : ICU_HEBREW.get(month);
    }

    private static int dayOfMonth(LocalDate date, String like, Calendar hebrew) {
        if (HIJRI.contains(like)) {
            return hijri(date)[1];
        }
        return CHINESE.contains(like) ? chinese(date).getDay() : hebrew.get(Calendar.DAY_OF_MONTH);
    }

    /** the Chinese date from 6tail's lunar: ICU's astronomical Chinese calendar misses some new moons close to midnight */
    private static Lunar chinese(LocalDate date) {
        return Solar.fromYmd(date.getYear(), date.getMonthValue(), date.getDayOfMonth()).getLunar();
    }

    /** the n-th weekday of the month, e.g. 3 MON JAN; there is no fifth Monday in every month */
    public static Annual nthWeekday(int n, String weekday, String month) {
        return year -> {
            LocalDate date = LocalDate.of(year, month(month), 1)
                    .with(TemporalAdjusters.nextOrSame(dayOfWeek(weekday))).plusWeeks(n - 1);
            if (n < 1 || date.getMonthValue() != month(month)) {
                throw new java.time.DateTimeException("no " + n + " " + weekday + " " + month + " in " + year);
            }
            return date;
        };
    }

    /** the last weekday of the month, e.g. LAST MON MAY */
    public static Annual lastWeekday(String weekday, String month) {
        return year -> LocalDate.of(year, month(month), 1).with(TemporalAdjusters.lastInMonth(dayOfWeek(weekday)));
    }

    /** Western Easter Sunday (anonymous Gregorian algorithm) */
    public static final Annual EASTER = year -> {
        int a = year % 19, b = year / 100, c = year % 100, d = b / 4, e = b % 4;
        int g = (8 * b + 13) / 25, h = (19 * a + b - d - g + 15) % 30, i = c / 4, k = c % 4;
        int l = (32 + 2 * e + 2 * i - h - k) % 7, m = (a + 11 * h + 22 * l) / 451;
        int month = (h + l - 7 * m + 114) / 31, day = (h + l - 7 * m + 114) % 31 + 1;
        return LocalDate.of(year, month, day);
    };

    /** EQUINOX MAR, SOLSTICE JUN, EQUINOX SEP, SOLSTICE DEC: the sun at 0, 90, 180, 270 degrees, in UTC + offset minutes */
    public static Annual season(String kind, String month, int offset) {
        int index = List.of("MAR", "JUN", "SEP", "DEC").indexOf(month);
        return year -> {
            if (index < 0 || (index % 2 == 0) != kind.equals("EQUINOX")) {
                throw new java.time.DateTimeException("no " + kind + " in " + month);
            }
            return sunAt(90 * index, year, offset);
        };
    }

    /** SOLARTERM 1 to 24, counted from Lichun (315 degrees); SOLARTERM 5 is Qingming (15 degrees) */
    public static Annual solarTerm(int term, int offset) {
        return year -> {
            if (term < 1 || term > 24) {
                throw new java.time.DateTimeException("no solar term " + term);
            }
            return sunAt((term + 20) % 24 * 15, year, offset);
        };
    }

    /** the same in a time zone such as Asia/Tokyo, with its daylight saving time */
    public static Annual season(String kind, String month, java.time.ZoneId zone) {
        int index = List.of("MAR", "JUN", "SEP", "DEC").indexOf(month);
        return year -> {
            if (index < 0 || (index % 2 == 0) != kind.equals("EQUINOX")) {
                throw new java.time.DateTimeException("no " + kind + " in " + month);
            }
            return sunAt(90 * index, year, zone);
        };
    }

    /** the same in a time zone such as Asia/Shanghai */
    public static Annual solarTerm(int term, java.time.ZoneId zone) {
        return year -> {
            if (term < 1 || term > 24) {
                throw new java.time.DateTimeException("no solar term " + term);
            }
            return sunAt((term + 20) % 24 * 15, year, zone);
        };
    }

    /** UTC+9, UTC-4: the offset in minutes */
    public static int zone(String text) {
        return Integer.parseInt(text.substring(3)) * 60;
    }

    // the terms of VSOP87D (Meeus, Astronomical Algorithms, appendix III) with A >= 100: A (1e-8 rad or AU), B, C
    private static final double[][][] EARTH_L = {
        {{175347046, 0, 0}, {3341656, 4.6692568, 6283.07585}, {34894, 4.6261024, 12566.1517}, {3418, 2.8288658, 3.5231183},
         {3497, 2.744118, 5753.3848849}, {3136, 3.6276704, 77713.7714681}, {2676, 4.4180835, 7860.4193924},
         {2343, 6.1351624, 3930.2096962}, {1273, 2.0370966, 529.6909651}, {1324, 0.7424636, 11506.7697698},
         {902, 2.0450544, 26.2983198}, {1199, 1.1096294, 1577.3435424}, {857, 3.5084916, 398.1490034},
         {780, 1.1788265, 5223.6939198}, {990, 5.2326813, 5884.9268466}, {753, 2.5333905, 5507.5532387},
         {505, 4.5829256, 18849.22755}, {492, 4.2050664, 775.5226113}, {357, 2.9195412, 0.0673103},
         {284, 1.8986903, 796.2980068}, {243, 0.3448114, 5486.7778432}, {317, 5.8490195, 11790.6290887},
         {271, 0.3148861, 10977.0788047}, {206, 4.8064661, 2544.3144199}, {205, 1.8694781, 5573.1428014},
         {202, 2.457678, 6069.7767546}, {126, 1.0830263, 20.7753955}, {156, 0.8330607, 213.2990954},
         {115, 0.6454491, 0.9803211}, {103, 0.6359985, 4694.0029547}, {102, 4.2667982, 7.113547},
         {132, 3.4111828, 2942.4634233}, {102, 0.9756922, 15720.8387849}},
        {{628331966747.0, 0, 0}, {206059, 2.6782346, 6283.07585}, {4303, 2.6351265, 12566.1517}, {425, 1.5904698, 3.5231183},
         {109, 2.96618, 1577.3435424}, {119, 5.7955749, 26.2983198}},
        {{52919, 0, 0}, {8720, 1.0720967, 6283.07585}, {309, 0.8672882, 12566.1517}},
        {{289, 5.843842, 6283.07585}},
        {{114, 3.1415927, 0}}};
    private static final double[][][] EARTH_R = {
        {{100013989, 0, 0}, {1670700, 3.0984635, 6283.07585}, {13956, 3.0552461, 12566.1517}},
        {{103019, 1.1074897, 6283.07585}}};

    private static double vsop(double[][][] series, double tau) {
        double sum = 0;
        for (int n = series.length - 1; n >= 0; n--) {
            double term = 0;
            for (double[] t : series[n]) {
                term += t[0] * Math.cos(t[1] + t[2] * tau);
            }
            sum = sum * tau + term;
        }
        return sum * 1e-8;
    }

    /** the apparent longitude of the sun in degrees (Meeus, chapter 25, with VSOP87, nutation and aberration) */
    private static double sunLongitude(double jde) {
        double tau = (jde - 2451545) / 365250, t = 10 * tau;
        double omega = Math.toRadians(125.04452 - 1934.136261 * t), sun = Math.toRadians(280.4665 + 36000.7698 * t);
        double moon = Math.toRadians(218.3165 + 481267.8813 * t);
        double nutation = -17.20 * Math.sin(omega) - 1.32 * Math.sin(2 * sun) - 0.23 * Math.sin(2 * moon) + 0.21 * Math.sin(2 * omega);
        return Math.toDegrees(vsop(EARTH_L, tau)) + 180 + (nutation - 0.09033 - 20.4898 / vsop(EARTH_R, tau)) / 3600;
    }

    /** TD - UT in seconds: Espenak and Meeus' polynomials for 1986 to 2150, their long-term formula outside */
    private static double deltaT(double year) {
        double t = year - 2000, u = (year - 1820) / 100, longTerm = -20 + 32 * u * u;
        if (year >= 1986 && year < 2005) {
            return 63.86 + 0.3345 * t - 0.060374 * t * t + 0.0017275 * t * t * t + 0.000651814 * t * t * t * t
                    + 0.00002373599 * t * t * t * t * t;
        }
        if (year >= 2005 && year < 2050) {
            return 62.92 + 0.32217 * t + 0.005589 * t * t;
        }
        return year >= 2050 && year < 2150 ? longTerm - 0.5628 * (2150 - year) : longTerm;
    }

    /** the day in the year on which the sun's apparent longitude reaches the degrees, in UTC + offset minutes */
    private static LocalDate sunAt(int degrees, int year, int offset) {
        return LocalDate.ofEpochDay((long) Math.floor(sunUniversal(degrees, year) + offset / 1440.0 - 2440587.5));
    }

    /** the same in a time zone */
    private static LocalDate sunAt(int degrees, int year, java.time.ZoneId zone) {
        double days = sunUniversal(degrees, year) - 2440587.5;
        return java.time.Instant.ofEpochMilli(Math.round(days * 86400000)).atZone(zone).toLocalDate();
    }

    /** the Julian day (UT) on which the sun's apparent longitude reaches the degrees in the year */
    private static double sunUniversal(int degrees, int year) {
        double day = 79 + degrees * 365.2422 / 360;  // days after 1 January, from the March equinox on
        if (day > 365.2422) {
            day -= 365.2422;
        }
        double jde = LocalDate.of(year, 1, 1).toEpochDay() + 2440587.5 + day;
        for (int i = 0; i < 50; i++) {
            double step = 58 * Math.sin(Math.toRadians(degrees - sunLongitude(jde)));
            jde += step;
            if (Math.abs(step) < 1e-7) {
                break;
            }
        }
        return jde - deltaT(year + day / 365.25) / 86400;
    }

    /** what > NEXT and > PREV look for: the first match strictly after (direction 1) or before (-1) a date */
    public interface Anchor {
        LocalDate from(LocalDate date, int direction, Context context);
    }

    /** how many years NEXT and PREV look for a lunar date: the 30th of a month can be missing for more than ten */
    private static final int LUNAR_SEARCH_YEARS = 20;

    public static Anchor annual(Annual annual) {
        if (annual instanceof LunarAnnual lunar) {
            return (date, direction, context) -> lunar.nearest(date, direction);
        }
        return (date, direction, context) -> {
            LocalDate match = annual.in(date.getYear());
            return Integer.signum(match.compareTo(date)) == direction ? match : annual.in(date.getYear() + direction);
        };
    }

    public static Anchor weekday(String weekday) {
        return (date, direction, context) -> date.with(direction > 0
                ? TemporalAdjusters.next(dayOfWeek(weekday)) : TemporalAdjusters.previous(dayOfWeek(weekday)));
    }

    /** NEXT {MON, FRI}, NEXT {1 FEB, 1 MAY}: the nearest match of any of the anchors */
    public static Anchor anyOf(List<Anchor> anchors) {
        return (date, direction, context) -> {
            LocalDate nearest = null;
            for (Anchor anchor : anchors) {
                LocalDate found = anchor.from(date, direction, context);
                if (nearest == null || Integer.signum(nearest.compareTo(found)) == direction) {
                    nearest = found;
                }
            }
            return nearest;
        };
    }

    /** 1ST, 2ND, 3RD, 4TH, 11TH, 21ST as a count; the suffix must fit the number */
    public static int ordinal(String text) {
        int n = Integer.parseInt(text.substring(0, text.length() - 2));
        String suffix = n % 100 >= 11 && n % 100 <= 13 ? "TH"
                : n % 10 == 1 ? "ST" : n % 10 == 2 ? "ND" : n % 10 == 3 ? "RD" : "TH";
        if (!text.endsWith(suffix)) {
            throw new IllegalArgumentException("not an ordinal: " + text);
        }
        return n;
    }

    public static final Anchor BUSINESS_DAY = (date, direction, context) ->
            plusBusinessDays(date, direction, context.market());

    /** FD: a fixing day of the fixing calendar */
    public static final Anchor FIXING_DAY = (date, direction, context) ->
            plusBusinessDays(date, direction, context.fixing());

    public static final Anchor IMM = (date, direction, context) -> direction > 0 ? nextImm(date) : previousImm(date);

    /** the occurrence of the event strictly after (before) the date, in its year or the next (previous) */
    public static Anchor eventAnchor(String name) {
        return (date, direction, context) -> {
            for (int year : new int[] {date.getYear(), date.getYear() + direction}) {
                List<LocalDate> found = occurrences(name, year, context).stream()
                        .filter(occurrence -> Integer.signum(occurrence.compareTo(date)) == direction).toList();
                if (!found.isEmpty()) {
                    return direction > 0 ? found.get(0) : found.get(found.size() - 1);
                }
            }
            throw new IllegalArgumentException("no " + name + (direction > 0 ? " after " : " before ") + date);
        };
    }

    public static Expr next(Expr expr, Anchor anchor) {
        return context -> anchor.from(expr.at(context), 1, context);
    }

    public static Expr previous(Expr expr, Anchor anchor) {
        return context -> anchor.from(expr.at(context), -1, context);
    }

    public static Expr next(Expr expr, int count, Anchor anchor) {
        return next(expr, times(count, anchor));
    }

    public static Expr previous(Expr expr, int count, Anchor anchor) {
        return previous(expr, times(count, anchor));
    }

    /** NEXT 3RD FRI: the anchor found {@code count} times, each time from the one before */
    public static Anchor times(int count, Anchor anchor) {
        return (date, direction, context) -> {
            if (count < 1) {
                throw new IllegalArgumentException("count must be positive: " + count);
            }
            for (int i = 0; i < count; i++) {
                date = anchor.from(date, direction, context);
            }
            return date;
        };
    }

    /**
     * > 3RD WED IN MONTH: the anchor found {@code count} times from the day before the period of the date starts;
     * > 2ND LAST BD IN MONTH ({@code fromEnd}): backwards from the day after it ends; an error if that leaves the period
     */
    public static Expr select(Expr expr, int count, boolean fromEnd, Anchor anchor, String period) {
        return context -> select(expr.at(context), count, fromEnd, anchor, period, context);
    }

    /** the same for a date */
    public static LocalDate select(LocalDate date, int count, boolean fromEnd, Anchor anchor, String period, Context context) {
        if (count < 1) {
            throw new IllegalArgumentException("count must be positive: " + count);
        }
        String unit = period.equals("HALFYEAR") ? "H" : period.substring(0, 1);   // WEEK, MONTH, QUARTER, YEAR
        LocalDate first = roll(date, "BO" + unit, context.market());
        LocalDate last = roll(date, "EO" + unit, context.market());
        LocalDate found = fromEnd ? last.plusDays(1) : first.minusDays(1);
        for (int i = 0; i < count; i++) {
            found = anchor.from(found, fromEnd ? -1 : 1, context);
        }
        if (found.isBefore(first) || found.isAfter(last)) {
            throw new IllegalArgumentException("no " + count + ". match in the " + period.toLowerCase() + " of " + date);
        }
        return found;
    }

    /**
     * FOLLOWING, PRECEDING, MODFOLLOWING (following unless that leaves the month, then preceding);
     * BOW, EOW, BOM, EOM, BOQ, EOQ, BOH, EOH, BOY, EOY (first and last day of week (Monday to Sunday), month, quarter,
     * half year and year)
     */
    public static Expr roll(Expr expr, String convention) {
        return context -> roll(expr.at(context), convention, context.market());
    }

    public static LocalDate roll(LocalDate date, String convention, Market market) {
        switch (convention) {
            case "FOLLOWING": return market.isBusinessDay(date) ? date : plusBusinessDays(date, 1, market);
            case "PRECEDING": return market.isBusinessDay(date) ? date : plusBusinessDays(date, -1, market);
            case "MODFOLLOWING": {
                LocalDate following = roll(date, "FOLLOWING", market);
                return following.getMonth() == date.getMonth() ? following : roll(date, "PRECEDING", market);
            }
            case "BOW": return date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
            case "EOW": return date.with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY));
            case "BOM": return date.withDayOfMonth(1);
            case "EOM": return date.with(TemporalAdjusters.lastDayOfMonth());
            case "BOQ": return date.withDayOfMonth(1).withMonth((date.getMonthValue() - 1) / 3 * 3 + 1);
            case "EOQ": return roll(roll(date, "BOQ", market).plusMonths(2), "EOM", market);
            case "BOH": return date.withDayOfMonth(1).withMonth((date.getMonthValue() - 1) / 6 * 6 + 1);
            case "EOH": return roll(roll(date, "BOH", market).plusMonths(5), "EOM", market);
            case "BOY": return date.withDayOfYear(1);
            case "EOY": return date.with(TemporalAdjusters.lastDayOfYear());
            default: throw new IllegalArgumentException("unknown convention: " + convention);
        }
    }

    /** one item of an observance such as {SAT - 1D, SUN + 1D} */
    public record Shift(DayOfWeek weekday, TemporalAmount amount, int sign) {
    }

    public static Shift shift(String weekday, TemporalAmount amount, int sign) {
        return new Shift(dayOfWeek(weekday), amount, sign);
    }

    /** the first shift for the weekday of the date applies; shifts don't chain */
    public static Expr observe(Expr expr, List<Shift> shifts) {
        List<Shift> copy = new ArrayList<>(shifts);
        return context -> observe(expr.at(context), copy, context);
    }

    /** the same for a date */
    public static LocalDate observe(LocalDate date, List<Shift> shifts, Context context) {
        for (Shift shift : shifts) {
            if (shift.weekday() == date.getDayOfWeek()) {
                return plus(date, shift.amount(), shift.sign(), context.market(), context.fixing());
            }
        }
        return date;
    }

    private static final List<String> MONTHS =
            List.of("JAN", "FEB", "MAR", "APR", "MAY", "JUN", "JUL", "AUG", "SEP", "OCT", "NOV", "DEC");
    private static final List<String> WEEKDAYS = List.of("MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN");
    private static final List<String> HIJRI = List.of("MUHARRAM", "SAFAR", "RABIALAWWAL", "RABIALTHANI", "JUMADAALULA",
            "JUMADAALAKHIRA", "RAJAB", "SHABAN", "RAMADAN", "SHAWWAL", "DHULQADAH", "DHULHIJJAH");
    private static final List<String> HEBREW = List.of("NISAN", "IYAR", "SIVAN", "TAMMUZ", "AV", "ELUL", "TISHRI", "HESHVAN",
            "KISLEV", "TEVET", "SHEVAT", "ADAR", "ADARII");
    private static final List<String> CHINESE = List.of("ZHENGYUE", "ERYUE", "SANYUE", "SIYUE", "WUYUE", "LIUYUE", "QIYUE",
            "BAYUE", "JIUYUE", "SHIYUE", "DONGYUE", "LAYUE");

    private static int month(String name) {
        return MONTHS.indexOf(name) + 1;
    }

    private static DayOfWeek dayOfWeek(String name) {
        return DayOfWeek.of(WEEKDAYS.indexOf(name) + 1);
    }

    /**
     * IF DAY 8..14 APR: the condition for onlyOn, the date only on these days of the month (of that Gregorian month);
     * the days run upwards from 1 to 31
     */
    public static List<String> days(int first, int last, String month) {
        if (first < 1 || last > 31 || first > last) {
            throw new IllegalArgumentException("days must run from 1 to 31 upwards: " + first + ".." + last);
        }
        if (month != null && !MONTHS.contains(month)) {
            throw new IllegalArgumentException("IF DAY takes a Gregorian month, not " + month);
        }
        return List.of("DAY " + first + " " + last + (month == null ? "" : " " + month));
    }

    /** a list of dates; an item that yields no date (see onlyOn) is left out, an event yields one per occurrence */
    public static Rule list(List<Expr> exprs) {
        List<Expr> copy = new ArrayList<>(exprs);
        return context -> copy.stream().flatMap(expr -> values(expr, context).stream()).filter(Objects::nonNull)
                .toList();
    }

    /** 24 DEC IF MON TUE WED THU: the date on these weekdays, otherwise none (null) */
    public static Expr onlyOn(Expr expr, List<String> weekdays) {
        if (weekdays.size() == 1 && weekdays.get(0).startsWith("DAY ")) {   // from days(): IF DAY 8..14 APR
            String[] spec = weekdays.get(0).split(" ");
            int first = Integer.parseInt(spec[1]), last = Integer.parseInt(spec[2]);
            int month = spec.length > 3 ? month(spec[3]) : 0;
            return context -> {
                LocalDate date = expr.at(context);
                return date != null && date.getDayOfMonth() >= first && date.getDayOfMonth() <= last
                        && (month == 0 || date.getMonthValue() == month) ? date : null;
            };
        }
        Set<DayOfWeek> days = new HashSet<>();
        weekdays.forEach(weekday -> days.add(dayOfWeek(weekday)));
        return context -> {
            LocalDate date = expr.at(context);
            return days.contains(date.getDayOfWeek()) ? date : null;
        };
    }

    /** {@code count} times D (day), W (week), M (month), Q (quarter), H (half year), Y (year) or B (business day) */
    public static TemporalAmount period(int count, String unit) {
        switch (unit) {
            case "D": return Period.ofDays(count);
            case "W": return Period.ofWeeks(count);
            case "M": return Period.ofMonths(count);
            case "Q": return Period.ofMonths(3 * count);
            case "H": return Period.ofMonths(6 * count);
            case "Y": return Period.ofYears(count);
            case "B": return new BusinessDays(count);
            case "F": return new FixingDays(count);
            default: throw new IllegalArgumentException("unknown unit: " + unit);
        }
    }

    /** business days; which days these are depends on the market, so they are only applied by plus(…, market) */
    public record BusinessDays(int count) implements TemporalAmount {

        @Override
        public long get(TemporalUnit unit) {
            throw new UnsupportedTemporalTypeException("business days have no unit: " + unit);
        }

        @Override
        public List<TemporalUnit> getUnits() {
            return List.of();
        }

        @Override
        public Temporal addTo(Temporal temporal) {
            throw new UnsupportedTemporalTypeException("business days need a market");
        }

        @Override
        public Temporal subtractFrom(Temporal temporal) {
            throw new UnsupportedTemporalTypeException("business days need a market");
        }
    }

    /** fixing days; which days these are depends on the fixing calendar, so they are only applied by plus(…, fixing) */
    public record FixingDays(int count) implements TemporalAmount {

        @Override
        public long get(TemporalUnit unit) {
            throw new UnsupportedTemporalTypeException("fixing days have no unit: " + unit);
        }

        @Override
        public List<TemporalUnit> getUnits() {
            return List.of();
        }

        @Override
        public Temporal addTo(Temporal temporal) {
            throw new UnsupportedTemporalTypeException("fixing days need a fixing calendar");
        }

        @Override
        public Temporal subtractFrom(Temporal temporal) {
            throw new UnsupportedTemporalTypeException("fixing days need a fixing calendar");
        }
    }

    /** the sign of a step: -1 counts back from the first endpoint, as a swap schedule from its maturity; 0 for none */
    public static int signum(TemporalAmount step) {
        if (step instanceof BusinessDays days) {
            return Integer.signum(days.count());
        }
        if (step instanceof FixingDays days) {
            return Integer.signum(days.count());
        }
        Period period = (Period) step;
        return period.isZero() ? 0 : period.isNegative() ? -1 : 1;
    }

    /** a step, -3M: the step counted backwards */
    public static TemporalAmount negated(TemporalAmount step) {
        if (step instanceof BusinessDays days) {
            return new BusinessDays(-days.count());
        }
        if (step instanceof FixingDays days) {
            return new FixingDays(-days.count());
        }
        return ((Period) step).negated();
    }

    public static boolean isPositive(TemporalAmount step) {
        if (step instanceof BusinessDays days) {
            return days.count() > 0;
        }
        if (step instanceof FixingDays days) {
            return days.count() > 0;
        }
        Period period = (Period) step;
        return !period.isZero() && !period.isNegative();
    }

    /** date plus amount (minus for sign -1): periods as in java.time, business days of the market */
    public static LocalDate plus(LocalDate date, TemporalAmount amount, int sign, Market market) {
        return plus(date, amount, sign, market, WEEKENDS);
    }

    /** ... and fixing days of the fixing calendar */
    public static LocalDate plus(LocalDate date, TemporalAmount amount, int sign, Market market, Market fixing) {
        if (amount instanceof FixingDays days) {
            return plusBusinessDays(date, sign * days.count(), fixing);
        }
        if (amount instanceof BusinessDays days) {
            return plusBusinessDays(date, sign * days.count(), market);
        }
        return sign > 0 ? date.plus(amount) : date.minus(amount);
    }

    /** date moved by count business days of the market, backwards if count is negative */
    public static LocalDate plusBusinessDays(LocalDate date, int count, Market market) {
        int step = Integer.signum(count);
        for (int days = 0; days != count; ) {
            date = date.plusDays(step);
            if (market.isBusinessDay(date)) {
                days += step;
            }
        }
        return date;
    }

    /** the IMM date (third Wednesday of March, June, September or December) strictly after date */
    public static LocalDate nextImm(LocalDate date) {
        for (LocalDate month = date.withDayOfMonth(1); ; month = month.plusMonths(1)) {
            LocalDate imm = month.with(TemporalAdjusters.dayOfWeekInMonth(3, DayOfWeek.WEDNESDAY));
            if (month.getMonthValue() % 3 == 0 && imm.isAfter(date)) {
                return imm;
            }
        }
    }

    /** the IMM date strictly before date */
    public static LocalDate previousImm(LocalDate date) {
        for (LocalDate month = date.withDayOfMonth(1); ; month = month.minusMonths(1)) {
            LocalDate imm = month.with(TemporalAdjusters.dayOfWeekInMonth(3, DayOfWeek.WEDNESDAY));
            if (month.getMonthValue() % 3 == 0 && imm.isBefore(date)) {
                return imm;
            }
        }
    }

    /** start + k * step */
    private static LocalDate nth(LocalDate start, TemporalAmount step, int k, Context context) {
        if (step instanceof BusinessDays days) {
            return plusBusinessDays(start, k * days.count(), context.market());
        }
        if (step instanceof FixingDays days) {
            return plusBusinessDays(start, k * days.count(), context.fixing());
        }
        return start.plus(((Period) step).multipliedBy(k));
    }

    /** start + k * step while not past end, in ascending order also for a negative step */
    private static List<LocalDate> range(LocalDate start, TemporalAmount step, LocalDate end, Context context) {
        int sign = signum(step);
        List<LocalDate> dates = new ArrayList<>();
        for (int k = 0; ; k++) {
            LocalDate date = nth(start, step, k, context);
            if (sign * date.compareTo(end) > 0) {
                if (sign < 0) {
                    java.util.Collections.reverse(dates);
                }
                return dates;
            }
            dates.add(date);
        }
    }

    /** ]a : step : b] or [a : step : b[: date is the left-out endpoint or beyond it, in the direction of the step */
    private static boolean outside(LocalDate date, LocalDate start, LocalDate end, boolean startOut, boolean endOut, int sign) {
        return startOut && sign * date.compareTo(start) <= 0 || endOut && sign * date.compareTo(end) >= 0;
    }
}
