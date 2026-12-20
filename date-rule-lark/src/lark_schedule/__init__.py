"""The shared "schedule" example parsed with Lark; the same grammar runs as Earley and as LALR(1) parser.

parse() returns the rule: a function of semantics.Context (base date, market and events) that is evaluated later.
"""
from datetime import date

from lark import Lark, Token, Transformer, v_args
from lark.exceptions import VisitError

from . import semantics

PARSERS = {name: Lark.open("schedule.lark", rel_to=__file__, parser=name) for name in ("lalr", "earley")}


@v_args(inline=True)
class Rules(Transformer):
    """builds the rule bottom-up from the parse tree: every node becomes a function of the context"""

    def exprs(self, *items):
        return lambda context: [d for item in items for d in semantics.values(item, context) if d is not None]


    def item(self, expr, *rest):
        return self._item(expr, *rest)

    def picked_item(self, pick, start, *rest):
        if isinstance(start, Token):
            start = semantics.event(str(start)[1:])
        shifts = [r for r in rest if callable(r) and not isinstance(r, semantics.OnDays)]
        others = [r for r in rest if not callable(r) or isinstance(r, semantics.OnDays)]
        return semantics.pick(*pick, self._item(self.expr(start, *shifts), *others))

    def pick(self, ordinal, last):
        return semantics.ordinal(str(ordinal)), last is not None

    def series_every_day(self, start_out, first, last, end_out):
        return self.series(start_out, first, None, last, end_out)

    def _item(self, expr, *rest):
        for step in rest:
            if not isinstance(step, (Token, semantics.OnDays)):
                include, operand, shifts = step
                expr = self.expr(semantics.combined(expr, include, operand), *shifts)
        weekdays = {str(w) for w in rest if isinstance(w, Token)}
        days = [r for r in rest if isinstance(r, semantics.OnDays)]
        if not weekdays and not days:
            return expr
        keep = days[0] if days else semantics.only_on(weekdays)
        return lambda context: keep(expr(context))

    def if_day(self, first, last, month):
        return semantics.on_days(int(first), int(last), str(month) if month else None)

    def include(self, operand, *shifts):
        return True, operand, shifts

    def exclude(self, operand, *shifts):
        return False, operand, shifts

    def single_operand(self, date):
        return [date]

    def set_operand(self, *exprs):
        return list(exprs)

    def dates_in_year(self, *annuals):
        return semantics.dates_in_year(annuals)

    def series(self, start_out, first, step, last, end_out, step_market=None):
        step = step or semantics.period(1, "D")
        if last is None and end_out:
            raise ValueError("an open series ends with ]")
        if step.is_zero():
            raise ValueError(f"step must not be zero: {step}")
        return semantics.series_date(first, step, last, start_out, end_out, step_market)

    def element(self, series):
        return series

    def start_in(self):
        return False

    def start_out(self):
        return True

    def end_in(self):
        return False

    def end_out(self):
        return True

    def endpoint(self, start, *shifts):
        return self.expr(start, *shifts)

    def expr(self, start, *shifts):
        def at(context):
            d = start(context)
            for shift in shifts:
                d = shift(d, context)
            return d
        return at

    def plus(self, period):
        return lambda d, context: semantics.plus(d, period, 1, context.market, context.fixing)

    def minus(self, period):
        return lambda d, context: semantics.plus(d, period, -1, context.market, context.fixing)

    def imm(self):
        return lambda d, context: semantics.next_imm(d)

    def spot(self, pair):
        return lambda d, context: context.market.spot(d, pair and str(pair))

    def fix(self, pair):
        return lambda d, context: semantics.fix(d, pair and str(pair), context.fixing)

    def fixing_day(self):
        return semantics.fixing_day_anchor

    def roll(self, convention):
        return lambda d, context: semantics.roll(d, str(convention), context.market)

    def next(self, ordinal, anchor):
        return semantics.repeat(anchor, 1, semantics.ordinal(ordinal and str(ordinal)))

    def prev(self, ordinal, anchor):
        return semantics.repeat(anchor, -1, semantics.ordinal(ordinal and str(ordinal)))

    def select(self, count, anchor, period):
        n, from_end = count
        return semantics.select(anchor, n, from_end, str(period))

    def from_start(self, ordinal):
        return semantics.ordinal(str(ordinal)), False

    def last(self):
        return 1, True

    def from_end(self, ordinal):
        return semantics.ordinal(str(ordinal)), True

    def observance(self, *shifts):
        return lambda d, context: semantics.observe(d, shifts, context.market, context.fixing)

    def observe_plus(self, weekday, period):
        return str(weekday), period, 1

    def observe_minus(self, weekday, period):
        return str(weekday), period, -1

    def any_of(self, *anchors):
        return semantics.any_of(anchors)

    def weekday(self, weekday):
        return semantics.weekday_anchor(str(weekday))

    def business_day(self):
        return semantics.business_day_anchor

    def imm_anchor(self):
        return semantics.imm_anchor

    def annual_anchor(self, annual):
        return semantics.annual_anchor(annual)

    def event_anchor(self, name):
        return semantics.event_anchor(str(name)[1:])

    def base(self):
        return semantics.base

    def tom(self):
        return lambda context: semantics.plus_business_days(semantics.base(context), 1, context.market)

    def spot_date(self, pair):
        return lambda context: context.market.spot(semantics.base(context), pair and str(pair))

    def in_year(self, annual):
        return semantics.in_year(annual)

    def event(self, name):
        return semantics.event(str(name)[1:])

    def month_day(self, day, month):
        return semantics.month_day(int(day), str(month))

    def nth_weekday(self, n, weekday, month):
        return semantics.nth_weekday(int(n), str(weekday), str(month))

    def last_weekday(self, weekday, month):
        return semantics.last_weekday(str(weekday), str(month))

    def easter(self):
        return semantics.easter

    def season(self, kind, month, zone):
        return semantics.season(str(kind), str(month), semantics.zone(zone and str(zone)))

    def solar_term(self, term, zone):
        return semantics.solar_term(int(term), semantics.zone(zone and str(zone)))

    def iso(self, y, m, d):
        value = date(int(y), int(m), int(d))
        return lambda context: value

    def german(self, d, m, y):
        return self.iso(y, m, d)

    def us(self, m, d, y):
        return self.iso(y, m, d)

    def period(self, n, unit):
        return semantics.period(int(n), str(unit))

    def negative_step(self, step):
        return step.times(-1)


def parse(text, parser="lalr"):
    """the rule of a schedule; evaluate it with rule(semantics.Context(base, market, events))

    :raises lark.exceptions.UnexpectedInput: on a syntax error
    :raises ValueError: on an invalid date or a range without positive step
    """
    tree = PARSERS[parser].parse(text)
    try:
        return Rules().transform(tree)
    except VisitError as e:
        raise e.orig_exc from None
