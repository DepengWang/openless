#!/usr/bin/env node
// [LOCAL-ONLY] Compiles the stroke, phrase-association and English TSV dictionaries into
// the binary files the IME memory-maps at runtime (see ImeDictionaryFiles.kt).
// The TSVs stay in android/assets as the source; only the .bin files ship.
//
// Parsing and ordering mirror the old in-memory loaders exactly
// (StrokeInputRepository.ensureLoaded(), StrokePhraseRepository.ensureLoaded()):
// same filters, same stable frequency sort, same per-prefix buckets, same
// top-12 per trie node. Keys are sorted by UTF-16 code unit, which is what
// Kotlin's String.compareTo() uses for the binary search.
//
// File layout, little-endian:
//   header (24 bytes): "OLD1", int kind (1 stroke, 2 phrase, 3 English), 8-byte content
//                      hash, int body length, int reserved
//   body: int section count, then (int offset, int byteLength) per section
//         (offsets relative to the body start), then the 8-aligned sections.

import { createHash } from 'node:crypto';
import { readFileSync, writeFileSync, existsSync, mkdirSync } from 'node:fs';
import { join, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

const KIND_STROKE = 1;
const KIND_PHRASE = 2;
const KIND_ENGLISH = 3;
const ENGLISH_NODE_TOP_N = 20;
const PREFIX_INDEX_LENGTH = 4;
const NODE_TOP_N = 12;

/** Kotlin's useLines(): \r\n, \n and \r all end a line; no trailing empty line. */
function lines(path) {
  const text = readFileSync(path, 'utf8');
  const out = text.split(/\r\n|\n|\r/);
  if (out.length && out[out.length - 1] === '') out.pop();
  return out;
}

/** Kotlin's split('\t', limit = 2). */
function split2(line) {
  const i = line.indexOf('\t');
  return i < 0 ? [line] : [line.slice(0, i), line.slice(i + 1)];
}

/** Kotlin's String.toLongOrNull() / toIntOrNull() for plain decimal input. */
function parseInteger(text, max) {
  if (text === undefined || !/^[+-]?\d+$/.test(text)) return null;
  const value = BigInt(text);
  if (value > BigInt(max) || value < -BigInt(max) - 1n) return null;
  return Number(value);
}

function byUtf16(a, b) {
  return a < b ? -1 : a > b ? 1 : 0;
}

class Writer {
  constructor() { this.sections = []; }
  ints(values) {
    const buf = Buffer.alloc(values.length * 4);
    values.forEach((v, i) => buf.writeInt32LE(v, i * 4));
    this.sections.push(buf);
  }
  longs(values) {
    const buf = Buffer.alloc(values.length * 8);
    values.forEach((v, i) => buf.writeBigInt64LE(BigInt(v), i * 8));
    this.sections.push(buf);
  }
  /** A string table: offsets (in UTF-16 units) then the UTF-16LE characters. */
  strings(values) {
    const offsets = [0];
    let total = 0;
    for (const s of values) { total += s.length; offsets.push(total); }
    this.ints(offsets);
    this.sections.push(Buffer.from(values.join(''), 'utf16le'));
  }
  finish(kind) {
    const count = this.sections.length;
    let offset = 4 + count * 8;
    const align = (n) => (n + 7) & ~7;
    offset = align(offset);
    const directory = Buffer.alloc(4 + count * 8);
    directory.writeInt32LE(count, 0);
    const parts = [];
    let cursor = offset;
    this.sections.forEach((section, i) => {
      directory.writeInt32LE(cursor, 4 + i * 8);
      directory.writeInt32LE(section.length, 8 + i * 8);
      parts.push({ at: cursor, section });
      cursor = align(cursor + section.length);
    });
    const body = Buffer.alloc(cursor);
    directory.copy(body, 0);
    for (const { at, section } of parts) section.copy(body, at);
    const header = Buffer.alloc(24);
    header.write('OLD1', 0, 'ascii');
    header.writeInt32LE(kind, 4);
    createHash('sha256').update(body).digest().copy(header, 8, 0, 8);
    header.writeInt32LE(body.length, 16);
    return Buffer.concat([header, body]);
  }
}

export function compileStroke(dictPath, frequencyPath) {
  const freq = new Map();
  for (const line of lines(frequencyPath)) {
    const parts = split2(line);
    const weight = parseInteger(parts[1], 9223372036854775807n);
    if (parts.length === 2 && parts[0].length > 0 && weight !== null) freq.set(parts[0], weight);
  }
  const entries = [];
  for (const line of lines(dictPath)) {
    const parts = split2(line);
    if (parts.length === 2 && parts[0].length > 0 && /^[hspnz]*$/.test(parts[1])) entries.push([parts[0], parts[1]]);
  }
  // sortedByDescending: stable, missing frequency counts as 0.
  const indexed = entries.map((e, i) => [e, i]);
  indexed.sort((a, b) => (freq.get(b[0][0]) ?? 0) - (freq.get(a[0][0]) ?? 0) || a[1] - b[1]);
  const sorted = indexed.map(([e]) => e);

  const buckets = new Map([['', sorted.map((_, i) => i)]]);
  const codesByChar = new Map();
  sorted.forEach(([char, code], i) => {
    for (let len = 1; len <= Math.min(PREFIX_INDEX_LENGTH, code.length); len++) {
      const key = code.slice(0, len);
      if (!buckets.has(key)) buckets.set(key, []);
      buckets.get(key).push(i);
    }
    if (!codesByChar.has(char)) codesByChar.set(char, []);
    codesByChar.get(char).push(i);
  });

  const w = new Writer();
  w.strings(sorted.map(([c]) => c));
  w.strings(sorted.map(([, code]) => code));
  const bucketKeys = [...buckets.keys()].sort(byUtf16);
  w.strings(bucketKeys);
  const bucketStart = [0];
  const bucketItems = [];
  for (const key of bucketKeys) { for (const v of buckets.get(key)) bucketItems.push(v); bucketStart.push(bucketItems.length); }
  w.ints(bucketStart);
  w.ints(bucketItems);
  const charKeys = [...codesByChar.keys()].sort(byUtf16);
  w.strings(charKeys);
  w.longs(charKeys.map((c) => freq.get(c) ?? 0));
  const charStart = [0];
  const charItems = [];
  for (const key of charKeys) { for (const v of codesByChar.get(key)) charItems.push(v); charStart.push(charItems.length); }
  w.ints(charStart);
  w.ints(charItems);
  return { buffer: w.finish(KIND_STROKE), entries: sorted.length, buckets: bucketKeys.length };
}

export function compilePhrases(phrasesPath) {
  const phrases = [];
  const nodes = new Map();
  for (const line of lines(phrasesPath)) {
    const parts = split2(line);
    const phrase = parts[0];
    const weight = parseInteger(parts[1], 2147483647) ?? 0;
    if (phrase.length >= 2 && phrase.length <= 8 && weight > 0) {
      const id = phrases.length;
      phrases.push([phrase, weight]);
      for (let len = 1; len <= phrase.length; len++) {
        const key = phrase.slice(0, len);
        if (!nodes.has(key)) nodes.set(key, []);
        nodes.get(key).push(id);
      }
    }
  }
  // finalizeNode(): distinctBy text (first seen), stable sort by weight desc, take 12.
  const keys = [...nodes.keys()].sort(byUtf16);
  const topStart = [0];
  const topItems = [];
  for (const key of keys) {
    const seen = new Set();
    const distinct = [];
    for (const id of nodes.get(key)) {
      const text = phrases[id][0];
      if (!seen.has(text)) { seen.add(text); distinct.push(id); }
    }
    const ranked = distinct.map((id, i) => [id, i])
      .sort((a, b) => phrases[b[0]][1] - phrases[a[0]][1] || a[1] - b[1])
      .slice(0, NODE_TOP_N)
      .map(([id]) => id);
    for (const v of ranked) topItems.push(v);
    topStart.push(topItems.length);
  }
  const w = new Writer();
  w.strings(phrases.map(([p]) => p));
  w.ints(phrases.map(([, weight]) => weight));
  w.strings(keys);
  w.ints(topStart);
  w.ints(topItems);
  return { buffer: w.finish(KIND_PHRASE), phrases: phrases.length, nodes: keys.length };
}

/**
 * Mirrors EnglishCandidateProvider's old trie: words in file order, first
 * occurrence wins, and each prefix keeps the first 20 words that pass through
 * it (the file is frequency-sorted). Raw counts are stored; the IME applies
 * its own log bucketing, so the arithmetic stays the same code as before.
 */
export function compileEnglish(path) {
  const words = [];
  const seen = new Set();
  const nodes = new Map();
  for (const line of lines(path)) {
    const parts = split2(line);
    const word = parts[0];
    const weight = parseInteger(parts[1], 2147483647) ?? 0;
    if (word.length > 0 && weight > 0 && !seen.has(word)) {
      seen.add(word);
      const id = words.length;
      words.push([word, weight]);
      for (let len = 1; len <= word.length; len++) {
        const key = word.slice(0, len);
        if (!nodes.has(key)) nodes.set(key, []);
        const top = nodes.get(key);
        if (top.length < ENGLISH_NODE_TOP_N) top.push(id);
      }
    }
  }
  const keys = [...nodes.keys()].sort(byUtf16);
  const topStart = [0];
  const topItems = [];
  for (const key of keys) {
    for (const v of nodes.get(key)) topItems.push(v);
    topStart.push(topItems.length);
  }
  const w = new Writer();
  w.strings(words.map(([word]) => word));
  w.ints(words.map(([, weight]) => weight));
  w.strings(words.map(([word]) => word).sort(byUtf16));
  w.strings(keys);
  w.ints(topStart);
  w.ints(topItems);
  return { buffer: w.finish(KIND_ENGLISH), words: words.length, nodes: keys.length };
}

/** Writes stroke.bin, phrases.bin and english.bin from the TSVs in srcDir into destDir. */
export function compileImeDictionaries(srcDir, destDir, log = console.log) {
  if (!existsSync(destDir)) mkdirSync(destDir, { recursive: true });
  const stroke = compileStroke(join(srcDir, 'stroke.dict.tsv'), join(srcDir, 'stroke-frequency.tsv'));
  writeFileSync(join(destDir, 'stroke.bin'), stroke.buffer);
  const phrase = compilePhrases(join(srcDir, 'phrases.dict.tsv'));
  writeFileSync(join(destDir, 'phrases.bin'), phrase.buffer);
  const english = compileEnglish(join(srcDir, 'english-frequency.tsv'));
  writeFileSync(join(destDir, 'english.bin'), english.buffer);
  log(`[ime-dict] english.bin ${english.words} words, ${english.nodes} nodes, ${english.buffer.length} bytes`);
  log(`[ime-dict] stroke.bin ${stroke.entries} entries, ${stroke.buckets} buckets, ${stroke.buffer.length} bytes; ` +
    `phrases.bin ${phrase.phrases} phrases, ${phrase.nodes} nodes, ${phrase.buffer.length} bytes`);
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const here = dirname(fileURLToPath(import.meta.url));
  const src = process.argv[2] ?? join(here, '../assets');
  const dest = process.argv[3] ?? src;
  compileImeDictionaries(src, dest);
}
