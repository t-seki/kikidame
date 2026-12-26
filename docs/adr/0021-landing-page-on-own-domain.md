---
date: 2026-12-26
---
紹介ページは `https://kikidame.tseki.net/`（Cloudflare Workers）に置き、ソースはこの repo の `site/` に置く。

## 決定

1. **紹介ページを `https://kikidame.tseki.net/`（Cloudflare Workers）に置き、ソースはこの repo の `site/` に置く。** 公開に要るテスターの入口が要るため。ソースを同じ repo に置けば、機能を変える PR で紹介ページも直せる
2. **書体（BIZ UDPGothic）は Google Fonts から読み込む。アクセス解析と外のスクリプトは読み込まない。** 作者のほかの製品と同じ書体と骨組みにそろえるため
3. **本番以外のブランチの Preview は作らず、`workers.dev` の URL でも出さない。**
4. **プライバシー ポリシーの正本は `PRIVACY.md` のまま。** ADR 0014 の決定は変えない。紹介ページからはリンクする

## 受け入れること

- ページを開くと、見た人の IP アドレスなどが Google に送られる（書体を Google Fonts から読み込むため）

## 退けた案

- **GitHub Pages に置く** — 作者のほかの製品とドメインがそろわない
- **書体を自前で置く** — 日本語の書体のファイルは大きい
- **プライバシー ポリシーも紹介ページへ移す** — Play とアプリに書いた URL が変わる
