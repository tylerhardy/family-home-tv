# Security

Family Home TV runs on a TV in a family's living room and a server on their home network, so please report a
security problem privately, not in a public issue.

## How to report

Use GitHub's private vulnerability reporting: open the
[Security tab](https://github.com/tylerhardy/family-home-tv/security) and choose **Report a vulnerability**. Only
the maintainer sees the report.

Please include what is affected, the steps to reproduce it, and what an attacker could do with it.

## What counts

- A way past the parent PIN on the TV: opening a locked app or input without it, or changing the rules from the
  TV without it.
- The launcher reaching anything on the network other than the household's own server, or exposing data to other
  apps on the TV.
- The companion app (`companion/`): a way in without the password or the proxy's login, a way for the TV's token to
  do more than the `/tv/` routes allow, or a cross-site request it acts on.
- The tools under `family/tools/` running commands on the TV that their usage line doesn't describe.

A problem in CleanYourTV itself (the debloat tools, lists and launcher this project builds on) belongs with
upstream: see [its security policy](https://github.com/Gathin23/cleanyourtv/blob/main/SECURITY.md).

## Supported versions

The latest release.
