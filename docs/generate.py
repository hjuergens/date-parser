"""Generates docs/index.html from the grammars and examples/schedule.txt of the repository.

Run from anywhere after changing a grammar or the shared test cases:  python3 docs/generate.py
"""
import html
import json
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
REPO = "https://github.com/hjuergens/date-parser/blob/main/"


def between(path, start, end, include_end=False):
    """Lines from the first line matching start up to (excluding) the first later line matching end."""
    lines = (ROOT / path).read_text(encoding="utf-8").splitlines()
    i = next(n for n, l in enumerate(lines) if re.search(start, l))
    j = next(n for n in range(i + 1, len(lines)) if re.search(end, lines[n]))
    block = lines[i:j + 1 if include_end else j]
    while block and not block[-1].strip():
        block.pop()
    text = "\n".join(block).expandtabs(4)
    indent = min(len(l) - len(l.lstrip()) for l in text.splitlines() if l.strip())
    return "\n".join(l[indent:] for l in text.splitlines())


def code(text):
    """Escape and mark comments for subtle coloring."""
    out = []
    for line in html.escape(text).splitlines():
        line = re.sub(r"(//.*|/\*.*?\*/|\(\* .*? \*\))$", r'<span class="c">\1</span>', line)
        out.append(line)
    return "\n".join(out)


TOOLS = [
    dict(id="antlr-java", skipped=True, name="ANTLR 4 · Java", kind="ALL(*) · adaptive LL", lang="Java",
         file="date-rule-antlr-java/src/main/antlr4/io/github/hjuergens/time/DateSchedule.g4",
         snippet=lambda f: between(f, r"^// periods are applied", r"^// \{SAT"),
         values="Actions with <code>returns […]</code> attributes",
         errors="Throwing error listener plus <code>BailErrorStrategy</code>",
         pitfall="<code>$start</code> is reserved (the rule's first token), so the range labels are <code>first</code>/<code>last</code>."),
    dict(id="antlr-python", skipped=True, name="ANTLR 4 · Python", kind="ALL(*) · adaptive LL", lang="Python",
         file="date-rule-antlr-python/src/antlr_schedule/__init__.py",
         snippet=lambda f: between(f, r"# shifts are applied", r"def visitNext"),
         values="Visitor over the parse tree; the grammar has no actions",
         errors="Error listener on lexer and parser that raises",
         pitfall="Java actions can't be generated into Python, so the grammar is copied without them. An alternative label may not repeat a rule's name, so <code>&gt; 3RD WED IN MONTH</code> is <code># selectIn</code>, not <code># select</code>."),
    dict(id="combinators", skipped=True, name="Scala combinators", kind="Recursive descent with backtracking", lang="Scala 2.13",
         file="date-rule-combinators/src/main/scala/de/juergens/text/ScheduleParsers.scala",
         snippet=lambda f: between(f, r"def date:", r"def period:") + "\n\n" + between(f, r"def shift:", r"^  }$", True),
         values="<code>^^</code> functions, <code>foldLeft</code> over the shifts",
         errors="<code>NoSuccess</code> result, turned into an exception",
         pitfall="None: the grammar is ordinary Scala code, there is no generator step."),
    dict(id="coco", name="Coco/R", kind="LL(1)", lang="Java",
         file="date-rule-coco/src/main/coco/Schedule.atg",
         snippet=lambda f: between(f, r"Expr<out ScheduleSemantics.Expr d>", r"Spot<out String code>"),
         values="<code>(. … .)</code> actions with <code>out</code> parameters",
         errors="<code>errors.count</code>, messages written to a stream",
         pitfall="Error recovery keeps running semantic actions on incomplete input, so they must not throw."),
    dict(id="javacc", name="JavaCC", kind="LL(k), here LL(1)", lang="Java",
         file="date-rule-javacc/src/main/javacc/Schedule.jj",
         snippet=lambda f: between(f, r"^ScheduleSemantics.Expr Expr", r"^String Spot"),
         values="Java code inside the productions; each declares its locals",
         errors="<code>ParseException</code>, <code>TokenMgrException</code>",
         pitfall="ParserGeneratorCC (used by the Maven plugin) rejects the classic <code>STATIC</code> option."),
    dict(id="sablecc", name="SableCC", kind="LALR(1) with typed AST", lang="Java",
         file="date-rule-sablecc/src/main/sablecc/schedule.grammar",
         snippet=lambda f: between(f, r"expr = date", r"period = ", True),
         values="Separate evaluator walking the generated typed tree",
         errors="<code>ParserException</code>, <code>LexerException</code>",
         pitfall="Elements that occur twice in one alternative need names: <code>[year]:number</code>, <code>[s1]:minus</code>."),
    dict(id="cup", name="JFlex + CUP", kind="LALR(1)", lang="Java",
         file="date-rule-cup-jflex/src/main/cup/schedule.cup",
         snippet=lambda f: between(f, r"^/\* periods are applied", r"^shifts ::="),
         values="<code>{: … :}</code> actions, left-recursive rules",
         errors="<code>parse()</code> throws on the first syntax error",
         pitfall="In the JFlex spec, <code>%cupsym</code> must come before <code>%cup</code>, or the EOF action refers to <code>sym</code>."),
    dict(id="bison", name="GNU Bison", kind="LALR(1)", lang="Java skeleton",
         file="date-rule-bison/src/main/resources/schedule.y",
         snippet=lambda f: between(f, r"^/\* periods are applied", r"^shifts:"),
         values="<code>{ … }</code> actions, left-recursive rules",
         errors="<code>parse()</code> returns <code>false</code>",
         pitfall="In Bison's Java skeleton <code>$$</code> is a plain <code>Object</code>; only <code>$1</code>…<code>$n</code> are typed."),
    dict(id="flex-bison", skipped=True, name="Flex + Bison · C", kind="LALR(1)", lang="C",
         file="date-rule-flex-bison/src/parser.y",
         snippet=lambda f: between(f, r"^/\* shifts are applied", r"^/\* \{SAT"),
         values="<code>{ … }</code> actions build a syntax tree, which a C evaluator walks with the context",
         errors="<code>yyparse()</code> returns non-zero; the scanner returns <code>YYerror</code> with its own message",
         pitfall="Token names become C enumerators in <code>parser.h</code>: a token <code>SEASON</code> and an enumerator <code>SEASON</code> of the tree can't both exist."),
    dict(id="peg", skipped=True, name="Peggy", kind="PEG · ordered choice", lang="JavaScript",
         file="date-rule-peg/schedule.pegjs",
         snippet=lambda f: between(f, r"^// periods are applied", r"^Observe$"),
         values="Action blocks; date arithmetic written by hand",
         errors="<code>SyntaxError</code> with expected tokens",
         pitfall="Peggy provides <code>range()</code> in actions, which silently shadows a helper of the same name."),
    dict(id="pest", skipped=True, name="pest", kind="PEG · ordered choice", lang="Rust",
         file="date-rule-pest/src/schedule.pest",
         snippet=lambda f: between(f, r"^// shifts are applied", r"^// NEXT \{MON, FRI\}"),
         values="Pairs copied into a syntax tree (<code>ast.rs</code>), which a separate interpreter evaluates",
         errors="<code>pest::error::Error</code> with the expected rules; evaluation returns a <code>Result</code>",
         pitfall="Without a <code>WHITESPACE</code> rule <code>~</code> skips nothing; with one it skips everywhere, also inside <code>2027-06-08</code> unless the token is atomic, so whitespace is an explicit silent rule <code>ws</code>, as <code>_</code> in Peggy."),
    dict(id="lark", name="Lark", kind="Earley and LALR(1), one grammar", lang="Python",
         file="date-rule-lark/src/lark_schedule/schedule.lark",
         snippet=lambda f: between(f, r"^// shifts are applied", r"^NUM:"),
         values="<code>Transformer</code>, one method per rule alias",
         errors="<code>UnexpectedInput</code>; <code>VisitError</code> wraps exceptions of the transformer",
         pitfall="In LALR mode the contextual lexer only tries tokens the parser can accept next, so <code>&gt;SPOTUSDCAD</code> parses; ANTLR's lexer reads <code>SPOTUS</code> as a pair and rejects it."),
    dict(id="instaparse", skipped=True, name="instaparse", kind="GLL · any context-free grammar", lang="Clojure",
         file="date-rule-instaparse/src/main/clojure/io/github/hjuergens/instaparse/schedule.ebnf",
         snippet=lambda f: between(f, r"^\(\* shifts are applied", r"^<anchor>"),
         values="<code>insta/transform</code>, one function per tag, calling the shared Java helper",
         errors="<code>insta/failure?</code> on the result, turned into an exception",
         pitfall="Scannerless with <code>:auto-whitespace</code>: whitespace may come between any two tokens, so a name like <code>@FOMC</code> must be a single regex to keep <code>@ FOMC</code> out."),
]

LINES = {"antlr-java": "99", "combinators": "215", "coco": "132", "javacc": "143", "sablecc": "88 + 131",
         "cup": "75 + 59", "bison": "198", "flex-bison": "160 + 94", "peg": "275", "pest": "93 + 425", "lark": "47 + 89", "antlr-python": "67 + 104",
         "instaparse": "44 + 48"}
LINE_NOTES = {"sablecc": "grammar + evaluator", "cup": "parser + lexer", "bison": "incl. hand-written scanner", "flex-bison": "parser + scanner",
              "peg": "incl. date arithmetic", "pest": "grammar + builder", "lark": "grammar + transformer", "antlr-python": "grammar + visitor",
              "instaparse": "grammar + transform"}

# shared test cases, grouped by the comment headers of schedule.txt: a header is a comment block after a blank line,
# its title the block's first line; comments between cases stay in the group
groups = []   # (title, market declarations, cases)
previous, header = "", None
for line in (ROOT / "examples/schedule.txt").read_text(encoding="utf-8").splitlines():
    if line.startswith("#") and not previous.strip():
        header = line[1:].strip()
    if line.strip() and not line.startswith("#"):
        if header is not None:
            groups.append((header, [], []))
            header = None
        if line.startswith(("market ", "event ")):
            groups[-1][1].append(line)
        else:
            arrow = line.rindex("=>")
            groups[-1][2].append((line[:arrow].strip(), line[arrow + 2:].strip()))
    previous = line
groups = [g for g in groups if g[2]]
case_count = sum(len(c) for _, _, c in groups)


def case_input(text):
    """the input, with the test context prefix [base market] set apart"""
    if not text:
        return "<em>(empty input)</em>"
    match = re.fullmatch(r"(\[[^]]*\]) (.*)", text)
    if match:
        return f'<span class="ctx">{html.escape(match[1])}</span> {html.escape(match[2])}'
    return html.escape(text)


def result(expected):
    if expected == "error":
        return '<span class="err">error</span>'
    if expected == "none":
        return '<span class="none">empty list</span>'
    return ", ".join(f"<span class=\"date\">{html.escape(d.strip())}</span>" for d in expected.split(","))


tabs = "\n".join(
    f'      <button role="tab" id="tab-{t["id"]}" aria-controls="panel-{t["id"]}" aria-selected="{"true" if i == 0 else "false"}" tabindex="{0 if i == 0 else -1}">{t["name"]}</button>'
    for i, t in enumerate(TOOLS))

panels = "\n".join(f'''    <div role="tabpanel" id="panel-{t["id"]}" aria-labelledby="tab-{t["id"]}"{"" if i == 0 else " hidden"}>
      <div class="panel-head">
        <span class="kind">{t["kind"]}</span><span class="lang">{t["lang"]}</span>
        <a href="{REPO}{t["file"]}">{html.escape(Path(t["file"]).name)} ↗</a>
      </div>
      <pre><code>{code(t["snippet"](t["file"]))}</code></pre>
{'      <p class="note">Series are skipped in this excerpt.</p>' + chr(10) if t.get("skipped") else ""}      <p class="pitfall"><strong>Pitfall.</strong> {t["pitfall"]}</p>
    </div>''' for i, t in enumerate(TOOLS))

rows = "\n".join(f'''        <tr>
          <th scope="row"><a href="{REPO}{t["file"]}">{t["name"]}</a></th>
          <td>{t["kind"]}</td>
          <td class="num">{LINES[t["id"]]}{f'<small>{LINE_NOTES[t["id"]]}</small>' if t["id"] in LINE_NOTES else ""}</td>
          <td>{t["values"]}</td>
          <td>{t["errors"]}</td>
        </tr>''' for t in TOOLS)

cases = "\n".join(
    f'      <section>\n      <h3>{html.escape(title)}</h3>\n'
    + "".join(f'      <p class="market"><code>{html.escape(m)}</code></p>\n' for m in markets)
    + '      <table class="cases">\n        <tbody>\n' + "\n".join(
        f'          <tr><td><code>{case_input(i)}</code></td><td>{result(e)}</td></tr>'
        for i, e in items) + "\n        </tbody>\n      </table>\n      </section>"
    for title, markets, items in groups)

# the playground: the Peggy grammar and the markets and events of schedule.txt, embedded in the page
peg_grammar = (ROOT / "date-rule-peg/schedule.pegjs").read_text(encoding="utf-8")
assert "</script" not in peg_grammar.lower()
declarations = {"markets": {}, "events": {}}
for line in (ROOT / "examples/schedule.txt").read_text(encoding="utf-8").splitlines():
    if line.startswith(("market ", "event ")):
        kind, rest = line.split(" ", 1)
        name, rule = rest.split("=", 1)
        declarations[kind + "s"][name.strip()] = rule.strip()
peg_context = json.dumps(declarations, indent=1).replace("</", "<\\/")

# the rule files of market-calendar and their check against market-calendar's own engine (the total row of its README)
rule_files = sorted((ROOT / "market-calendar").glob("*.rules"))
verified = re.search(r"^\| \*\*Total\*\* \| \*\*(\d+)\*\* \| \*\*(\d+)\*\* \| \*\*(\d+)\*\* \|$",
                     (ROOT / "market-calendar/README.md").read_text(encoding="utf-8"), re.M)
rules_verified = (f"Compared day by day with market-calendar's own engine for 2021 to 2031, {verified[2]} of {verified[1]} rules agree."
                  if verified else "")

page = (Path(__file__).parent / "page_template.html").read_text(encoding="utf-8")
page = (page.replace("{{TABS}}", tabs).replace("{{PANELS}}", panels).replace("{{ROWS}}", rows)
        .replace("{{CASES}}", cases).replace("{{CASE_COUNT}}", str(case_count))
        .replace("{{TOOL_COUNT}}", str(len(TOOLS))).replace("{{LANG_COUNT}}", str(len({t["lang"].split()[0] for t in TOOLS}))).replace("{{REPO}}", REPO)
        .replace("{{RULE_FILE_COUNT}}", str(len(rule_files)))
        .replace("{{RULES_VERIFIED}}", rules_verified)
        .replace("{{PEG_GRAMMAR}}", peg_grammar).replace("{{PEG_CONTEXT}}", peg_context))
(ROOT / "docs").mkdir(exist_ok=True)
(ROOT / "docs/index.html").write_text(page, encoding="utf-8")
print("cases:", case_count, "groups:", [t for t, _, _ in groups])
