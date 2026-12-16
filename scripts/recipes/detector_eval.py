#!/usr/bin/env python3
"""Recipe detector precision on the v2 PoC corpus, before (osrs-datasets as 1.x used it) and after (catalog.json).

The detector is the one from scratch/v2-poc/analysis/reverse_recipe.py: a sale whose FIFO basis is unknown or older
than 30 days is a recipe candidate when every non-coin input of a recipe making the sold item (or another dose of the
same potion) was bought in the 7 days before it, covering at least 50% of what the recipe needs.

Two measurements:
  A. Labeled: the sales users linked to a recorded recipe flip are ground truth. Each is run through the detector as if
     it were unlinked. precision = detections naming the recorded recipe / detections; recall = detections / sales.
     "strict" = same input and output items (coins and elemental runes ignored, a decant matches any decant of the
     potion); "lenient" = same output and at least one shared input.
  B. Unlabeled: candidates over unknown / old-basis sales (the analysis' headline numbers), per catalog, with a sample of
     the candidates only the new catalog finds, for hand inspection.

Needs the analysis loaders (load.py, engine.py) and the user files, which stay outside the repo (never commit them):
  python -I scripts/recipes/detector_eval.py --analysis ../scratch/v2-poc/analysis [--out report.md]
      [--upstream path/to/osrs-datasets]   (1.x recipes.json; default: ../osrs-datasets next to this repo)
"""
import argparse
import bisect
import json
import os
import random
import sys
from collections import Counter, defaultdict
from fractions import Fraction

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.normpath(os.path.join(HERE, '..', '..'))
CATALOG = os.path.join(ROOT, 'src', 'main', 'resources', 'com', 'flippingutilities', 'v2', 'recipes', 'catalog.json')
# 1.x recipes: recipes.json of a Flipping-Utilities/osrs-datasets checkout (--upstream)
UPSTREAM = os.path.normpath(os.path.join(ROOT, '..', 'osrs-datasets'))
DAY = 86400
COINS = 995
ELEMENTAL = {554, 555, 556, 557}


class Detector:
    def __init__(self, label, recipes, potions, rule='first'):
        """recipes: [(name, family, [(id, q)], [(id, q, byproduct)])]"""
        self.label = label + ('' if rule == 'first' else ', best coverage')
        self.rule = rule
        self.by_out = defaultdict(list)
        for name, fam, ins, outs in recipes:
            for oid, q, by in outs:
                if not by and oid != COINS:
                    self.by_out[oid].append((name, fam, ins, q))
        self.dose = {d['id']: (g['name'], d['dose']) for g in potions for d in g['doses']}

    def detect(self, item, t, qty, bought_before):
        if item in self.dose:
            gname, dose = self.dose[item]
            have = sum(bought_before(oid, t, 7 * DAY) * d for oid, (gn, d) in self.dose.items() if gn == gname and oid != item)
            if have >= Fraction(1, 2) * qty * dose:
                return ('Decant ' + gname, 'decant', gname, frozenset(), item)
        best, best_cov = None, None
        for name, fam, ins, outq in self.by_out.get(item, []):
            need = [(i, q) for i, q in ins if i != COINS and q > 0]
            if not need or outq <= 0:
                continue
            cov = min(Fraction(bought_before(i, t, 7 * DAY)) / (q * qty / outq) for i, q in need)
            if cov < Fraction(1, 2):
                continue
            hit = (name, fam, None, frozenset(i for i, _ in need if i not in ELEMENTAL), item)
            if self.rule == 'first':
                return hit
            # 'coverage': the recipe whose inputs were bought closest to the amounts needed, then the most inputs
            key = (-abs(min(cov, Fraction(2)) - 1), len(need))
            if best is None or key > best_cov:
                best, best_cov = hit, key
        return best


def old_detector(potions, rule='first'):
    rs = json.load(open(os.path.join(UPSTREAM, 'recipes.json'), encoding='utf8'))
    out = []
    for r in rs:
        ins = [(c['id'], Fraction(c['quantity'])) for c in r['inputs'] if c['id'] not in ELEMENTAL]
        outs = [(c['id'], Fraction(c['quantity']), False) for c in r['outputs']]
        if outs and all(q > 0 for _, q, _ in outs):
            out.append((r['name'], 'upstream', ins, outs))
    return Detector('1.x (osrs-datasets)', out, potions, rule)


def new_detector(rule='first'):
    cat = json.load(open(CATALOG, encoding='utf8'))
    out = []
    for r in cat['recipes']:
        ins = [(c['id'], Fraction(str(c['q']))) for c in r['in']]
        outs = [(c['id'], Fraction(str(c['q'])), bool(c.get('byproduct'))) for c in r['out']]
        out.append((r['name'], r['family'], ins, outs))
    return Detector('2.0 (catalog v%d)' % cat['version'], out, cat['potions'], rule), cat


def parse_key(key):
    ins, outs = key.split('|')
    f = lambda s: {int(x.split(':')[0]) for x in s.split(',') if x}
    return f(ins), f(outs)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--analysis', required=True, help='scratch/v2-poc/analysis (load.py, engine.py, ../data)')
    ap.add_argument('--out', help='write a markdown report here')
    ap.add_argument('--samples', action='store_true', help='list sampled sales (local use only: they are real trades)')
    ap.add_argument('--diff', action='store_true', help='print labeled sales the two catalogs judge differently')
    ap.add_argument('--upstream', default=UPSTREAM, help='osrs-datasets checkout, for the 1.x recipes.json')
    args = ap.parse_args()
    globals()['UPSTREAM'] = os.path.abspath(args.upstream)
    sys.path.insert(0, os.path.abspath(args.analysis))
    from load import load_all, load_mapping, gp  # noqa
    from engine import by_item, causal_fifo  # noqa

    mapping = load_mapping()
    name = lambda i: mapping.get(i, {}).get('name', str(i))
    new, cat = new_detector()
    old = old_detector(cat['potions'])
    detectors = [old, new, old_detector(cat['potions'], 'coverage'), new_detector('coverage')[0]]
    lines = ['# Recipe detector precision, 1.x recipes vs the v2 catalog', '',
             f'Catalog v{cat["version"]} ({cat["hash"]}), {len(cat["recipes"])} recipes. Corpus: the 4 PoC files.', '']
    totals = {d.label: Counter() for d in detectors}
    unl = {d.label: Counter() for d in detectors}
    new_only = []
    lost = []

    for n, a in enumerate(load_all(), 1):
        acc = f'account {n}'  # no player names in reports
        raw = by_item(a, consumed={})
        bidx = {}
        views_by_uuid = {}
        for iid, vs in raw.items():
            bb = sorted((v.o.t, v.qty) for v in vs if v.o.buy)
            pref = [0]
            for _, q in bb:
                pref.append(pref[-1] + q)
            bidx[iid] = ([t for t, _ in bb], pref)
            for v in vs:
                views_by_uuid[v.o.uuid] = v

        def bought_before(iid, t, window):
            if iid not in bidx:
                return 0
            ts_, pref = bidx[iid]
            return pref[bisect.bisect_right(ts_, t)] - pref[bisect.bisect_left(ts_, t - window)]

        # ---- A. labeled sales from recorded recipe flips
        for g in a['recipeFlipGroups']:
            tin, tout = parse_key(g['recipeKey'])
            tin_c = {i for i in tin if i != COINS and i not in ELEMENTAL}
            groups = {new.dose[i][0] for i in tin | tout if i in new.dose}
            truth_decant = len(groups) == 1 and all(i in new.dose for i in tin | tout)
            for fl in g.get('recipeFlips', g.get('fs', [])):
                for item_s, offers in fl.get('outputs', {}).items():
                    item = int(item_s)
                    for uuid, po in offers.items():
                        v = views_by_uuid.get(uuid)
                        amount = po.get('amountConsumed', 0)
                        if not v or v.o.buy or amount <= 0:
                            continue
                        for d in detectors:
                            c = totals[d.label]
                            c['sales'] += 1
                            hit = d.detect(item, v.o.t, amount, bought_before)
                            if not hit:
                                continue
                            c['fired'] += 1
                            hname, fam, dgroup, dins, _ = hit
                            if fam == 'decant':
                                strict = lenient = truth_decant and dgroup in groups
                            else:
                                strict = dins == tin_c and item in tout
                                lenient = item in tout and bool(dins & tin_c)
                            c['strict'] += strict
                            c['lenient'] += lenient
                            if args.diff and not lenient:
                                print('MISS', d.label, name(item), hname, g['recipeKey'], file=sys.stderr)

        # ---- B. unknown / old-basis sales (lenient FIFO with recorded recipes removed, as in the analysis)
        items = by_item(a)
        basis = {}
        for iid, vs in items.items():
            m, u, _ = causal_fifo(vs, lenient=True)
            for x in m:
                if x['kind'] != 'flip':
                    continue
                age = min(x['sell'].o.t - t for _, q, t in x['lots'])
                basis[id(x['sell'])] = 'old' if age >= 30 * DAY else 'fresh'
            for s, q in u:
                basis[id(s)] = 'unknown'
        for iid, vs in items.items():
            for s in vs:
                if s.o.buy or s.qty == 0 or basis.get(id(s), 'fresh') == 'fresh':
                    continue
                hits = {}
                for d in detectors:
                    h = d.detect(iid, s.o.t, s.qty, bought_before)
                    hits[d.label] = h
                    if h:
                        unl[d.label]['n'] += 1
                        unl[d.label]['gp'] += s.o.unit * s.qty
                ho, hn = hits[old.label], hits[new.label]
                if hn and not ho:
                    new_only.append((acc, name(iid), s.qty, hn[0], s.o.unit * s.qty))
                if ho and not hn:
                    lost.append((acc, name(iid), s.qty, ho[0], s.o.unit * s.qty))

    lines += ['## A. Labeled: sales linked to recorded recipe flips', '',
              '| recipes | labeled sales | detector fired (recall) | strict precision | lenient precision |', '|---|---|---|---|---|']
    for d in detectors:
        c = totals[d.label]
        pct = lambda x, y: f'{100 * x / y:.1f}%' if y else '-'
        lines.append(f'| {d.label} | {c["sales"]:,} | {c["fired"]:,} ({pct(c["fired"], c["sales"])}) | '
                     f'{pct(c["strict"], c["fired"])} | {pct(c["lenient"], c["fired"])} |')
    lines += ['', '## B. Unlabeled: unknown or old-basis sales', '', '| recipes | candidates | sale value |', '|---|---|---|']
    for d in detectors:
        lines.append(f'| {d.label} | {unl[d.label]["n"]:,} | {gp(unl[d.label]["gp"])} |')
    lines += ['', f'Candidates only the v2 catalog finds: {len(new_only):,} ({gp(sum(x[4] for x in new_only))}); '
                  f'only 1.x finds: {len(lost):,} ({gp(sum(x[4] for x in lost))}).', '']
    by_recipe = Counter()
    for x in new_only:
        by_recipe[x[3]] += x[4]
    lines += ['Top v2-only candidate recipes by sale value:', '']
    lines += [f'- {k}: {gp(v)}' for k, v in by_recipe.most_common(15)]
    if not args.samples:
        new_only, lost = [], []
        lines += ['', 'Per-sale samples are real trades: run with `--samples` locally, never commit them.']
    if new_only:
        lines += ['', 'Random sample of v2-only candidates (seed 7), for hand inspection:', '',
                  '| account | item sold | qty | recipe | value |', '|---|---|---|---|---|']
        for x in random.Random(7).sample(new_only, min(40, len(new_only))):
            lines.append(f'| {x[0]} | {x[1]} | {x[2]:,} | {x[3]} | {gp(x[4])} |')
    if lost:
        lines += ['', 'Random sample of candidates the v2 catalog no longer finds:', '',
                  '| account | item sold | qty | 1.x recipe | value |', '|---|---|---|---|---|']
        for x in random.Random(7).sample(lost, min(20, len(lost))):
            lines.append(f'| {x[0]} | {x[1]} | {x[2]:,} | {x[3]} | {gp(x[4])} |')
    notes = os.path.join(HERE, 'detector_eval_notes.md')
    if os.path.exists(notes):
        lines += ['', open(notes, encoding='utf8').read().rstrip()]
    text = '\n'.join(lines) + '\n'
    if args.out:
        with open(args.out, 'w', encoding='utf8') as f:
            f.write(text)
    print(text)


if __name__ == '__main__':
    main()
