#!/usr/bin/env python3
import os
import sys
import re
import argparse
from difflib import SequenceMatcher

FUNC_DECL_RE = re.compile(r'\b(?:fn|fun)\s+(?:<[^>]*>\s*)?[A-Za-z_][A-Za-z0-9_]*')
CFG_TEST_RE = re.compile(r'#\[\s*cfg\s*\(\s*test\s*\)\s*\]')


def strip_comments_and_strings(line):
    out = []
    i = 0
    n = len(line)
    in_str = False
    while i < n:
        ch = line[i]
        if in_str:
            if ch == '\\' and i + 1 < n:
                i += 2
                continue
            if ch == '"':
                in_str = False
            i += 1
        else:
            if ch == '/' and i + 1 < n and line[i + 1] == '/':
                break
            if ch == '"':
                in_str = True
                i += 1
            else:
                out.append(ch)
                i += 1
    return ''.join(out)


def compute_cc(code_block):
    cc = 1
    keywords = ['if', 'else if', 'when', 'match', 'for', 'while', 'loop', 'catch']
    for kw in keywords:
        pattern = r'\b' + kw + r'\b'
        cc += len(re.findall(pattern, code_block))
    cc += code_block.count('&&')
    cc += code_block.count('||')
    return cc


def skip_cfg_test_block(lines, idx):
    i = idx + 1
    n = len(lines)
    while i < n:
        clean = strip_comments_and_strings(lines[i]).strip()
        if not clean or clean.startswith('#['):
            i += 1
            continue
        if '{' in clean:
            brace_count = clean.count('{') - clean.count('}')
            i += 1
            while i < n and brace_count > 0:
                c = strip_comments_and_strings(lines[i])
                brace_count += c.count('{') - c.count('}')
                i += 1
            return i
        if ';' in clean:
            return i + 1
        i += 1
    return i


def find_body_start(lines, start_idx):
    paren_depth = 0
    found_paren = False
    limit = min(len(lines), start_idx + 16)
    for k in range(start_idx, limit):
        clean = strip_comments_and_strings(lines[k])
        for ch in clean:
            if ch == '(':
                paren_depth += 1
                found_paren = True
            elif ch == ')':
                paren_depth -= 1
            elif found_paren and paren_depth <= 0:
                if ch == ';':
                    return None
                if ch == '{':
                    return k
    return None


def extract_functions(filepath):
    with open(filepath, 'r', encoding='utf-8', errors='ignore') as f:
        content = f.read()

    is_rust = filepath.endswith('.rs')
    funcs = []
    lines = content.splitlines()
    i = 0
    while i < len(lines):
        line = lines[i]
        if is_rust and CFG_TEST_RE.search(line):
            i = skip_cfg_test_block(lines, i)
            continue

        clean = strip_comments_and_strings(line)
        if FUNC_DECL_RE.search(clean):
            body_start = find_body_start(lines, i)
            if body_start is None:
                i += 1
                continue
            func_lines = lines[i:body_start + 1]
            brace_count = sum(
                strip_comments_and_strings(l).count('{') - strip_comments_and_strings(l).count('}')
                for l in func_lines
            )
            start_idx = i
            i = body_start + 1
            while i < len(lines) and brace_count > 0:
                func_lines.append(lines[i])
                c = strip_comments_and_strings(lines[i])
                brace_count += c.count('{') - c.count('}')
                i += 1
            body = '\n'.join(func_lines)
            funcs.append((start_idx, body))
        else:
            i += 1
    return funcs


def collect_target_files(rust_only=False):
    targets = []
    for root, _, files in os.walk("rust_core/src"):
        for name in sorted(files):
            if name.endswith(".rs"):
                targets.append(os.path.join(root, name))

    if not rust_only:
        for base in ("shared/src/commonMain", "shared/src/androidMain"):
            for root, _, files in os.walk(base):
                norm_root = root.replace("\\", "/")
                if "/ui/" in norm_root or norm_root.endswith("/ui"):
                    continue
                for name in sorted(files):
                    if name.endswith(".kt") and name != "AppStrings.kt":
                        targets.append(os.path.join(root, name))

    return sorted(set(targets))


def main():
    parser = argparse.ArgumentParser(description="UB Code Quality Gate")
    parser.add_argument("--max-crap", type=float, default=10.0)
    parser.add_argument("--max-dup", type=float, default=0.80)
    parser.add_argument("--rust-only", action="store_true")
    args = parser.parse_args()

    target_files = collect_target_files(rust_only=args.rust_only)

    violations = 0
    all_functions = []

    for filepath in target_files:
        if not os.path.exists(filepath):
            continue
        funcs = extract_functions(filepath)
        for start_idx, body in funcs:
            if "test" in body.lower() and "fun test_" in body:
                continue
            cc = compute_cc(body)
            if cc > args.max_crap:
                print(f"CYCLOMATIC COMPLEXITY VIOLATION: CC {cc} > {int(args.max_crap)} in {filepath}:{start_idx+1}")
                violations += 1

            normalized_body = re.sub(r'\s+', ' ', body).strip()
            if body.count('\n') >= 9 and len(normalized_body) >= 180:
                all_functions.append((filepath, start_idx, normalized_body))

    for i in range(len(all_functions)):
        for j in range(i + 1, len(all_functions)):
            f1, s1, b1 = all_functions[i]
            f2, s2, b2 = all_functions[j]
            ratio = SequenceMatcher(None, b1, b2).ratio()
            if ratio >= args.max_dup:
                print(f"DUPLICATION VIOLATION: similarity {ratio:.2f} between {f1}:{s1+1} and {f2}:{s2+1}")
                violations += 1

    if violations > 0:
        print(f"Gate FAILED with {violations} violations.")
        sys.exit(1)
    else:
        print("Gate PASSED successfully.")
        sys.exit(0)


if __name__ == "__main__":
    main()
