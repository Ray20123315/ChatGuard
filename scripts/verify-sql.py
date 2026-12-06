#!/usr/bin/env python3
"""Validate literal SQL against real Python SQLite. Does not replace JDBC tests."""
import pathlib, re, sqlite3
root = pathlib.Path(__file__).resolve().parents[1]
source = (root / 'src/main/java/tw/chatguard/core/Store.java').read_text(encoding='utf-8')
con = sqlite3.connect(':memory:')
statements = re.findall(r's\.execute\("([^"\n]+)"\)', source)
for q in statements:
    con.execute(q)
print(f'PASS: SQLite schema initialization, {len(statements)} statements')
queries = set(re.findall(r'"((?:INSERT|UPDATE|DELETE|SELECT) [^"\n]+)"', source))
case_sql = re.search(r'CASE_SQL="([^"]+)"', source).group(1)
queries.discard(case_sql)
for q in sorted(queries):
    con.execute('EXPLAIN ' + q, [None] * q.count('?')).fetchall()
for tail in re.findall(r'(?:CASE_SQL\+|cases\()"(WHERE [^"]+|ORDER BY [^"]+)"', source):
    con.execute('EXPLAIN ' + case_sql + tail, [None] * tail.count('?')).fetchall()
print(f'PASS: SQLite query plan validation, {len(queries)} literal SQL statements plus dynamic case queries (not JDBC)')
