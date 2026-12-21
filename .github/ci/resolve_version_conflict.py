#!/usr/bin/env python3
"""化解 app/build.gradle.kts 里「只涉及版本号」的合并冲突。

背景：fork 维护自己的 versionCode/versionName 序列（238 / 2.38.8），上游也从
同一个基线往下写（235 / 2.38.5），两边永远在同一行撞车，但语义上并不冲突：
fork 的版本号代表 fork 自己的发布序列，应当保留 fork 侧。

判据（宁严勿宽）：
  只有当**每个**冲突块的 ours 侧与 theirs 侧都由「空行 / 注释行 / versionCode 行 /
  versionName 行」组成时，才把该块替换成 ours 侧。
  任何一块出现了别的行（依赖、SDK 版本、签名配置……）→ 整个文件不动，exit 3。

退出码：0 = 已按 fork 侧化解并写回；3 = 不可化解（文件保持原样，含冲突标记）
"""
import re
import sys

VERSION_LINE = re.compile(r'^\s*(versionCode|versionName)\s*[=:]')
COMMENT_LINE = re.compile(r'^\s*(//|/\*|\*|\*/)')


def is_version_only(lines):
    for raw in lines:
        line = raw.rstrip('\n')
        if not line.strip():
            continue
        if COMMENT_LINE.match(line):
            continue
        if VERSION_LINE.match(line):
            continue
        return False
    return True


def resolve(text):
    """返回 (new_text, blocks, ok)。blocks = [(ours_lines, theirs_lines)]"""
    out, blocks = [], []
    ours = theirs = None
    state = None  # None | 'ours' | 'theirs'
    for line in text.splitlines(keepends=True):
        stripped = line.rstrip('\n')
        if state is None and stripped.startswith('<<<<<<<'):
            state, ours, theirs = 'ours', [], []
            continue
        if state == 'ours' and stripped.startswith('======='):
            state = 'theirs'
            continue
        if state == 'theirs' and stripped.startswith('>>>>>>>'):
            state = None
            blocks.append((ours, theirs))
            if is_version_only(ours) and is_version_only(theirs):
                out.extend(ours)
            else:
                out.append('<<<<<<< \n')
                out.extend(ours)
                out.append('=======\n')
                out.extend(theirs)
                out.append('>>>>>>> \n')
            ours = theirs = None
            continue
        if state == 'ours':
            ours.append(line)
        elif state == 'theirs':
            theirs.append(line)
        else:
            out.append(line)

    if state is not None or not blocks:      # 标记不完整 / 根本没有冲突块
        return text, blocks, False
    ok = all(is_version_only(o) and is_version_only(t) for o, t in blocks)
    return ''.join(out), blocks, ok


def main(argv):
    if len(argv) < 2:
        print(__doc__)
        return 2
    path = argv[1]
    check_only = '--check' in argv[2:]
    with open(path, encoding='utf-8') as fh:
        text = fh.read()
    new_text, blocks, ok = resolve(text)
    for i, (o, t) in enumerate(blocks, 1):
        print(f'  block {i}: ours={len(o)} lines, theirs={len(t)} lines, '
              f'version-only={is_version_only(o) and is_version_only(t)}')
    if not ok:
        print(f'NOT-RESOLVABLE: {path}')
        return 3
    if not check_only:
        with open(path, 'w', encoding='utf-8') as fh:
            fh.write(new_text)
        print(f'RESOLVED: {path} (kept fork side)')
    else:
        print(f'RESOLVABLE: {path}')
    return 0


if __name__ == '__main__':
    sys.exit(main(sys.argv))
