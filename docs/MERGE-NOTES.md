# Headless + copy1 merge

Base: headless project. Automation (engine, screens, JS, dialog and shadow-root hooks) from copy1. Headless sessions and temporary e-mail reattached.

Verified: JS syntax check and copy1's 120 browser cases (the JS only).
Not verified: Kotlin compile, device run, live Mail.tm calls.

Not brought from copy1 (not automation): tab swipe, pull-to-refresh fix, redirect handling, update-banner removal.
Not kept from the old headless automation: its own recorder/executor fixes and the "Date" / "Date & Time" field types.
