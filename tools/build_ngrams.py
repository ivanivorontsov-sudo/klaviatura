#!/usr/bin/env python3
"""Klaviatura 1.6.0: conversational bigram / trigram models for swipe context and next-word prediction.

Source: Tatoeba sentences (https://tatoeba.org, CC BY 2.0 FR), merged with the existing Leipzig news
bigrams (CC BY). Every 20th sentence (id % 20 == 0) is held out for evaluation and not counted.

  python3 tools/build_ngrams.py ru DATA/rus.tsv DATA/ru_bigrams.leipzig.tsv HELDOUT_OUT
  python3 tools/build_ngrams.py en DATA/eng.tsv DATA/en_bigrams.leipzig.tsv HELDOUT_OUT
"""
import collections, os, re, sys
ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', 'app', 'src', 'main', 'assets', 'glide')
WORD = {'ru': re.compile(r"[а-яё]+(?:-[а-яё]+)*"), 'en': re.compile(r"[a-z]+(?:['-][a-z]+)*")}
MAX_BI = {'ru': 330_000, 'en': 230_000}
MAX_TRI = {'ru': 200_000, 'en': 160_000}

def norm(w): return w.replace('ё', 'е')
# Tatoeba's stock characters Tom and Mary appear in a huge share of sentences; n-grams with them are
# skipped so that «том» (that / volume) does not predict «мэри».
SKIP = {'том', 'тома', 'тому', 'томом', 'томе', 'мэри', 'tom', "tom's", 'mary', "mary's"}

def main(lang, sentences, leipzig, heldout_out):
    rx = WORD[lang]
    bi = collections.Counter(); tri = collections.Counter(); held = []
    with open(sentences, encoding='utf-8') as f:
        for line in f:
            p = line.rstrip('\n').split('\t')
            if len(p) < 3: continue
            words = [norm(w) for w in rx.findall(p[2].lower())]
            if len(words) < 2: continue
            if int(p[0]) % 20 == 0: held.append(' '.join(words)); continue
            for i in range(1, len(words)):
                if words[i] in SKIP or words[i - 1] in SKIP or (i >= 2 and words[i - 2] in SKIP):
                    if words[i] in SKIP or words[i - 1] in SKIP: continue
                    bi[(words[i - 1], words[i])] += 1; continue
                bi[(words[i - 1], words[i])] += 1
                if i >= 2: tri[(words[i - 2] + ' ' + words[i - 1], words[i])] += 1
    with open(heldout_out, 'w', encoding='utf-8') as fh: fh.write('\n'.join(held) + '\n')
    merged = collections.Counter()
    with open(leipzig, encoding='utf-8') as f:
        for line in f:
            p = line.rstrip('\n').split('\t')
            if len(p) == 3 and p[2].isdigit(): merged[(norm(p[0]), norm(p[1]))] += int(p[2])
    for k, c in bi.items():
        if c >= 2: merged[k] += c
    with open(os.path.join(ROOT, f'{lang}_bigrams.tsv'), 'w', encoding='utf-8') as fh:
        for (a, b), c in merged.most_common(MAX_BI[lang]): fh.write(f'{a}\t{b}\t{c}\n')
    with open(os.path.join(ROOT, f'{lang}_trigrams.tsv'), 'w', encoding='utf-8') as fh:
        for (a, b), c in tri.most_common(MAX_TRI[lang]):
            if c < 3: break
            fh.write(f'{a}\t{b}\t{c}\n')
    print(lang, 'bigrams', min(len(merged), MAX_BI[lang]), 'trigrams<=', MAX_TRI[lang], 'heldout', len(held))

if __name__ == '__main__': main(*sys.argv[1:5])
