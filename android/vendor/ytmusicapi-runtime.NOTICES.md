# Bundled YouTube Music search runtime

The Android search helper includes the following pure-Python packages, assembled from their official PyPI wheels:

| Package | Version | License | Project |
|---|---:|---|---|
| ytmusicapi | 1.12.4 | MIT | https://github.com/sigma67/ytmusicapi |
| requests | 2.32.5 | Apache-2.0 | https://github.com/psf/requests |
| certifi | 2025.11.12 | MPL-2.0 | https://github.com/certifi/python-certifi |
| charset-normalizer | 3.4.4 | MIT | https://github.com/jawah/charset_normalizer |
| idna | 3.11 | BSD-3-Clause | https://github.com/kjd/idna |
| urllib3 | 2.5.0 | MIT | https://github.com/urllib3/urllib3 |

The archive includes each package's license text. `charset-normalizer`'s platform-specific native extensions are omitted; its Python fallback is bundled. See `ytmusicapi-runtime.lock` for wheel hashes and the pinned archive hash. The ytmusicapi source repository is used under its MIT license; the Android application calls its public `YTMusic.search` API and does not copy GPL-licensed Android client code.
