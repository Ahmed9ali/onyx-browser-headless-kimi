# Automation dropdown tests

Real Chromium (Playwright) with touch taps against fixture pages in `fixtures/`.
`harness.js` plays the part of `AutomationEngine.kt` (one step per fid, Update ops, session store, "same dropdown" dedupe, acks).
It models the Kotlin rules; it is not the Kotlin code, so the Kotlin side still has to be checked on a device.

    npm i playwright && npx playwright install chromium
    node run.js            # all cases
    node run.js nerdwallet # only cases whose name contains the text
    TRACE=1 node dbg.js newdoc.html "#cc" wait:900   # tap sequence with page + engine logs

Results of the last run: `last-results.txt`.
