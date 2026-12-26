// Language-aware source scanning for `create-modular-monolith check`.
//
// The checker needs two things from a source file: the references it makes to
// other code (imports, `using` directives, qualified names) and the string
// literals it contains (where SQL lives). A small lexer per language family
// separates code, comments and strings so that neither step is fooled by the
// other: a module name inside a comment is not a reference, and `--` inside a
// Rust string is not a comment.

import path from "node:path";

export const LANGUAGE_BY_EXTENSION = {
  ".sql": "sql",
  ".cs": "csharp",
  ".rs": "rust",
  ".go": "go",
  ".ts": "typescript",
  ".tsx": "typescript",
  ".mts": "typescript",
  ".cts": "typescript",
  ".js": "typescript",
  ".jsx": "typescript",
  ".mjs": "typescript",
  ".cjs": "typescript",
  ".py": "python",
  ".java": "java",
  ".kt": "kotlin",
};

export function languageForFile(filePath) {
  return LANGUAGE_BY_EXTENSION[path.extname(filePath).toLowerCase()] ?? null;
}

// A `/` after one of these starts a JavaScript regular expression, not a division.
const REGEX_PREFIX_RE = /(?:[(,=:[!&|?{;*%~^]|=>|(?<!\+)\+|(?<!-)-|\b(?:return|case|typeof|in|of|void|do|else|yield|await))$/;
const REGEX_LITERAL_RE = /\/(?:[^\\/[\n]|\\.|\[(?:[^\]\\\n]|\\.)*\])+\/[a-z]*/y;

/**
 * Splits source text into code (comments and strings blanked with spaces, so
 * offsets and line numbers still line up) and a list of string literals.
 */
export function lexSource(text, language) {
  const code = text.split("");
  const strings = [];
  const hashComments = language === "python";
  let i = 0;

  const blank = (from, to) => {
    for (let k = from; k < to; k++) {
      if (code[k] !== "\n") code[k] = " ";
    }
  };
  const pushString = (start, end, valueStart, valueEnd) => {
    strings.push({ value: text.slice(valueStart, valueEnd), offset: start, end });
    blank(start, end);
  };
  // Reads a quoted string with backslash escapes; returns the index after the closing quote.
  const readEscaped = (start, quote, { multiline = true, doubledQuoteEscapes = false } = {}) => {
    let k = start + 1;
    while (k < text.length) {
      const ch = text[k];
      if (ch === "\\" && !doubledQuoteEscapes) {
        k += 2;
        continue;
      }
      if (ch === quote) {
        if (doubledQuoteEscapes && text[k + 1] === quote) {
          k += 2;
          continue;
        }
        return k + 1;
      }
      if (ch === "\n" && !multiline) return k;
      k += 1;
    }
    return text.length;
  };
  // Where a string's value ends: before its closing quote, or at the end of an unterminated input.
  const closeOf = (valueStart, end) =>
    end === text.length && !/['"`]/.test(text[end - 1] ?? "") ? end : Math.max(valueStart, end - 1);
  // A Kotlin "…" string: a `${…}` template expression may hold braces and quotes of its own.
  const readKotlinString = (start) => {
    let k = start + 1;
    let depth = 0;
    while (k < text.length) {
      const ch = text[k];
      if (ch === "\\") k += 2;
      else if (depth === 0 && ch === '"') return k + 1;
      else if (depth === 0 && ch === "\n") return k;
      else if (depth === 0 && ch === "$" && text[k + 1] === "{") {
        depth = 1;
        k += 2;
      } else if (depth > 0 && ch === '"') k = readKotlinString(k);
      else {
        if (depth > 0 && ch === "{") depth += 1;
        else if (depth > 0 && ch === "}") depth -= 1;
        k += 1;
      }
    }
    return text.length;
  };
  // Kotlin block comments nest, so the first "*/" does not always end one.
  const readNestedComment = (start) => {
    const marker = /\/\*|\*\//g;
    marker.lastIndex = start;
    let depth = 0;
    for (let m = marker.exec(text); m; m = marker.exec(text)) {
      depth += m[0] === "/*" ? 1 : -1;
      if (depth === 0) return marker.lastIndex;
    }
    return text.length;
  };
  const readUntil = (start, terminator) => {
    const end = text.indexOf(terminator, start);
    return end === -1 ? text.length : end + terminator.length;
  };

  // Reads a string fenced by three or more quotes from its first quote; returns the index after it.
  const readRaw = (start, quoteStart) => {
    const fence = /^"+/.exec(text.slice(quoteStart))[0];
    const valueStart = quoteStart + fence.length;
    const close = text.indexOf(fence, valueStart);
    const end = close === -1 ? text.length : close + fence.length;
    pushString(start, end, valueStart, close === -1 ? text.length : close);
    return end;
  };

  while (i < text.length) {
    const ch = text[i];
    const next = text[i + 1];

    // Comments
    if (hashComments && ch === "#") {
      const end = readUntil(i, "\n");
      blank(i, end);
      i = end;
      continue;
    }
    if (!hashComments && ch === "/" && next === "/") {
      const end = readUntil(i, "\n");
      blank(i, end);
      i = end;
      continue;
    }
    if (!hashComments && ch === "/" && next === "*") {
      const end = language === "kotlin" ? readNestedComment(i) : readUntil(i + 2, "*/");
      blank(i, end);
      i = end;
      continue;
    }

    if (language === "typescript" && ch === "/") {
      const before = text.slice(0, i).trimEnd();
      REGEX_LITERAL_RE.lastIndex = i;
      const literal = (before === "" || REGEX_PREFIX_RE.test(before.slice(-10))) && REGEX_LITERAL_RE.exec(text);
      if (literal) {
        blank(i, i + literal[0].length);
        i += literal[0].length;
        continue;
      }
    }

    // Python strings, with optional r/b/f/u prefixes and triple quotes.
    if (language === "python" && (ch === "'" || ch === '"' || /[rbfuRBFU]/.test(ch))) {
      const prefix = /^[rbfuRBFU]{0,2}(?=['"])/.exec(text.slice(i, i + 3));
      const prevIsIdent = i > 0 && /[A-Za-z0-9_]/.test(text[i - 1]);
      if (prefix && !(prefix[0].length > 0 && prevIsIdent)) {
        const q = i + prefix[0].length;
        const quote = text[q];
        const raw = /r/i.test(prefix[0]);
        if (text.slice(q, q + 3) === quote.repeat(3)) {
          let k = q + 3;
          while (k < text.length && text.slice(k, k + 3) !== quote.repeat(3)) {
            k += !raw && text[k] === "\\" ? 2 : 1;
          }
          const end = Math.min(text.length, k + 3);
          pushString(i, end, q + 3, Math.min(k, text.length));
          i = end;
          continue;
        }
        const end = readEscaped(q, quote, { multiline: false });
        pushString(i, end, q + 1, closeOf(q + 1, end));
        i = end;
        continue;
      }
    }

    // C# raw string literals ("""...""") and Java text blocks share a shape.
    if ((language === "csharp" || language === "java") && text.startsWith('"""', i)) {
      i = readRaw(i, i);
      continue;
    }
    // Kotlin raw strings have no escapes; quotes right before the closing fence belong to the value.
    if (language === "kotlin" && text.startsWith('"""', i)) {
      let close = text.indexOf('"""', i + 3);
      while (close !== -1 && text[close + 3] === '"') close += 1;
      const end = close === -1 ? text.length : close + 3;
      pushString(i, end, i + 3, close === -1 ? text.length : close);
      i = end;
      continue;
    }
    if (language === "kotlin" && ch === '"') {
      const end = readKotlinString(i);
      pushString(i, end, i + 1, closeOf(i + 1, end));
      i = end;
      continue;
    }
    // C# verbatim and interpolated strings: @"...", $"...", $@"...", @$"...".
    if (language === "csharp" && (ch === "@" || ch === "$")) {
      const m = /^(?:\$+@?|@\$*)(?=")/.exec(text.slice(i, i + 6));
      if (m) {
        const q = i + m[0].length;
        if (text.startsWith('"""', q)) {
          i = readRaw(i, q);
          continue;
        }
        const verbatim = m[0].includes("@");
        const end = readEscaped(q, '"', { doubledQuoteEscapes: verbatim, multiline: verbatim });
        pushString(i, end, q + 1, closeOf(q + 1, end));
        if (verbatim) strings.at(-1).value = strings.at(-1).value.replace(/""/g, '"');
        i = end;
        continue;
      }
    }
    // Rust raw strings: r"...", r#"..."#, br#"..."#.
    if (language === "rust" && (ch === "r" || ch === "b")) {
      const m = /^b?r(#*)"/.exec(text.slice(i, i + 40));
      const prevIsIdent = i > 0 && /[A-Za-z0-9_]/.test(text[i - 1]);
      if (m && !prevIsIdent) {
        const closer = `"${m[1]}`;
        const bodyStart = i + m[0].length;
        const close = text.indexOf(closer, bodyStart);
        const end = close === -1 ? text.length : close + closer.length;
        pushString(i, end, bodyStart, close === -1 ? text.length : close);
        i = end;
        continue;
      }
    }
    // Go raw strings and JavaScript/TypeScript template literals.
    if (ch === "`" && (language === "go" || language === "typescript")) {
      const end = language === "go" ? readUntil(i + 1, "`") : readEscaped(i, "`");
      pushString(i, end, i + 1, closeOf(i + 1, end));
      i = end;
      continue;
    }
    if (ch === '"') {
      const end = readEscaped(i, '"', { multiline: language === "rust" });
      pushString(i, end, i + 1, closeOf(i + 1, end));
      i = end;
      continue;
    }
    if (ch === "'") {
      if (language === "typescript") {
        const end = readEscaped(i, "'", { multiline: false });
        pushString(i, end, i + 1, closeOf(i + 1, end));
        i = end;
        continue;
      }
      // A character literal ('a', '\n', '\u{1F600}'); a Rust lifetime ('a) is left as code.
      const charLit = /^'(?:\\(?:u\{[0-9a-fA-F]+\}|u[0-9a-fA-F]{4}|x[0-9a-fA-F]{2}|.)|[^'\\\n])'/.exec(
        text.slice(i, i + 12),
      );
      if (charLit) {
        blank(i, i + charLit[0].length);
        i += charLit[0].length;
        continue;
      }
    }
    i += 1;
  }

  return { code: code.join(""), strings };
}

function makeLineLookup(text) {
  const starts = [0];
  for (let k = 0; k < text.length; k++) {
    if (text[k] === "\n") starts.push(k + 1);
  }
  return (offset) => {
    let lo = 0;
    let hi = starts.length - 1;
    while (lo < hi) {
      const mid = (lo + hi + 1) >> 1;
      if (starts[mid] <= offset) lo = mid;
      else hi = mid - 1;
    }
    return lo + 1;
  };
}

/** Expands a Rust use tree such as `crate::{a::b, c::{d, e}}` into flat paths. */
export function expandRustUseTree(tree) {
  const src = tree.replace(/\s+as\s+[A-Za-z_]\w*/g, "").replace(/\s+/g, "");
  const expand = (prefix, s) => {
    const results = [];
    let depth = 0;
    let start = 0;
    const items = [];
    for (let k = 0; k < s.length; k++) {
      if (s[k] === "{") depth += 1;
      else if (s[k] === "}") depth -= 1;
      else if (s[k] === "," && depth === 0) {
        items.push(s.slice(start, k));
        start = k + 1;
      }
    }
    items.push(s.slice(start));
    for (const item of items) {
      if (!item) continue;
      const brace = item.indexOf("{");
      if (brace === -1) {
        results.push([...prefix, ...item.split("::").filter(Boolean)]);
      } else {
        const head = item.slice(0, brace).split("::").filter(Boolean);
        const inner = item.slice(brace + 1, item.lastIndexOf("}"));
        results.push(...expand([...prefix, ...head], inner));
      }
    }
    return results;
  };
  return expand([], src).map((segments) => segments.filter((s) => s !== "self"));
}

const CHAIN_RE = /[A-Za-z_][A-Za-z0-9_]*(?:\s*(?:\.|::)\s*[A-Za-z_][A-Za-z0-9_]*)+/g;

/**
 * Returns the references a file makes, each either a list of name segments
 * (`{ segments, line }`) or a resolved file system path (`{ path, line }`).
 */
export function extractReferences({ text, language, filePath }) {
  const { code, strings } = lexSource(text, language);
  const lineOf = makeLineLookup(text);
  const refs = [];

  if (language === "csharp" || language === "java" || language === "kotlin" || language === "rust") {
    const addPath = (segments, line) => {
      if (language === "rust" && segments[0] === "super") {
        // Rust files other than mod.rs define a module below their parent folder.
        const { dir, name } = path.parse(filePath);
        const base = ["mod", "lib", "main"].includes(name) ? dir : path.join(dir, name);
        refs.push({ path: path.resolve(base, ...segments.map((s) => s === "super" ? ".." : s)), line });
      } else refs.push({ segments, line });
    };
    let remaining = code;
    if (language === "rust") {
      // Only scan the expanded paths. A prefix before a brace is not itself an import.
      remaining = code.replace(/\buse\s+([^;]+);/g, (statement, tree, index) => {
        for (const segments of expandRustUseTree(tree)) addPath(segments, lineOf(index));
        return " ".repeat(statement.length);
      });
    }
    for (const m of remaining.matchAll(CHAIN_RE)) {
      const segments = m[0].split(/\s*(?:\.|::)\s*/);
      addPath(segments, lineOf(m.index));
    }
  } else if (language === "go") {
    const importBlocks = [];
    for (const m of code.matchAll(/\bimport\s*\(([^)]*)\)/g)) {
      importBlocks.push([m.index, m.index + m[0].length]);
    }
    for (const s of strings) {
      const inBlock = importBlocks.some(([a, b]) => s.offset >= a && s.offset <= b);
      const single = /\bimport\s*(?:[A-Za-z_.][A-Za-z0-9_]*\s*)?$/.test(code.slice(Math.max(0, s.offset - 80), s.offset));
      if (inBlock || single) {
        refs.push({ segments: s.value.split("/"), line: lineOf(s.offset) });
      }
    }
  } else if (language === "typescript") {
    // The previous literal or statement delimiter bounds an import, regardless
    // of how many identifiers or lines precede "from".
    let start = 0;
    for (const s of strings) {
      const before = code.slice(start, s.offset);
      start = s.offset + 1;
      if (!/\b(?:import|export)\b[^;]*\bfrom\s*$/.test(before) &&
          !/\bimport\s*$/.test(before) && !/\b(?:import|require)\s*\(\s*$/.test(before)) continue;
      const line = lineOf(s.offset);
      if (s.value.startsWith(".")) {
        refs.push({ path: path.resolve(path.dirname(filePath), s.value), line });
      } else {
        refs.push({ segments: s.value.split("/"), line });
      }
    }
  } else if (language === "python") {
    for (const m of code.matchAll(/^[ \t]*from\s+(\.*)([\w.]*)\s+import\s+(\([^)]*\)|[^\n;]+)/gm)) {
      const dots = m[1].length;
      const segments = m[2] ? m[2].split(".") : [];
      const line = lineOf(m.index);
      let base = path.dirname(filePath);
      for (let k = 1; k < dots; k++) base = path.dirname(base);
      // The imported name may itself be a module or one of its public parts.
      for (const item of m[3].replace(/[()]/g, "").split(",")) {
        const name = item.trim().split(/\s+/)[0];
        if (!name) continue;
        if (dots) refs.push({ path: path.join(base, ...segments, name), line });
        else refs.push({ segments: [...segments, name], line });
      }
    }
    for (const m of code.matchAll(/^[ \t]*import\s+([^\n]+)/gm)) {
      for (const name of m[1].split(",")) {
        const clean = name.trim().split(/\s+/)[0];
        if (clean) refs.push({ segments: clean.split("."), line: lineOf(m.index) });
      }
    }
  }

  return { refs, strings: joinStrings(strings, code, language, lineOf) };
}

// What may stand between two literals of one concatenated string: `+`, with any
// names, member accesses and simple calls joined in, as in `"a" + COLUMNS + where() + "b"`.
const CONCATENATION_RE = /^\s*\+\s*(?:[\w.]+(?:\([\w\s.,]*\)|\[[\w\s.]*\])*\s*\+\s*)*$/;

/**
 * Joins the literals that the source concatenates into one string, so a query
 * split over several of them is read whole. A value that is only known at run
 * time becomes `?`. Newlines between literals are kept, so lines still match.
 */
function joinStrings(strings, code, language, lineOf) {
  const macros = language === "rust" ? concatMacros(code) : [];
  const joined = [];
  let previous = null;
  let depth = 0; // Open brackets before the current literal; Python joins adjacent literals across lines inside them.
  for (const s of strings) {
    const gap = code.slice(previous?.end ?? 0, s.offset);
    for (const ch of gap) {
      if ("([{".includes(ch)) depth += 1;
      else if (")]}".includes(ch)) depth -= 1;
    }
    const isJoined = previous && (
      CONCATENATION_RE.test(gap) ||
      (language === "python" && /^\s*$/.test(gap) && (depth > 0 || !gap.includes("\n"))) ||
      macros.some(([start, end]) => previous.offset > start && s.offset < end)
    );
    if (isJoined) {
      joined.at(-1).value += gap.replace(/[^\n]/g, "") + (/\w/.test(gap) ? "?" : "") + s.value;
    } else {
      joined.push({ value: s.value, line: lineOf(s.offset) });
    }
    previous = s;
  }
  return joined;
}

/** The source ranges of Rust `concat!(...)` calls, including nested parentheses. */
function concatMacros(code) {
  return [...code.matchAll(/\bconcat!\s*\(/g)].map((m) => {
    let end = m.index + m[0].length;
    for (let depth = 1; depth > 0 && end < code.length; end++) {
      if (code[end] === "(") depth += 1;
      else if (code[end] === ")") depth -= 1;
    }
    return [m.index, end];
  });
}
