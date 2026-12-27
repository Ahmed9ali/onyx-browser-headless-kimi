# onyx-fixes-7 (on top of onyx-fixes-6). Files: automation_recorder.js (now v45), automation_dropdown.js, automation_executor.js

1. mrd.com: the search box of the country list ("Search country...") was recorded as step 2. Search boxes of a list a picker just opened are never steps (90 s window, any entry path).
2. ourbit.com: the opener ("Referral Code (Optional) v") was not recorded because the collapsed box counted as "on screen". Visibility is now "a finger could hit it", and a tapped text that is the box's own caption always records the opener click.
3. xqa.io grouped custom select: rows split into small groups (2+2+1) and "2 rows, opener is not a drop-down" rejected the list. Options are now found by role / class, and a "Select ..." opener counts as a drop-down.
4. tutorialspoint multi-select sheet: new fallback for picker sheets with Cancel / Set: rows become the list, Cancel / Set are inside the popup (not steps), "multi-select" in the control's class / text means multi-choice.
5. Huawei year wheel: when the picture is right but no row is highlighted and the date text is still old: one real tap on the centre row, then one small real drag, to make the page pick it.
6. Logs: every CAPTURED line now shows type, kind, session state, picker state and the tapped element; when no popup is found, "POPUP rejected (...)" lines list why each floating layer was refused.

adb:  adb logcat -c   then   adb logcat | grep WebConsole    (PowerShell: adb logcat | Select-String WebConsole)
Send the lines containing:  CAPTURED | POPUP | IGNORED | session start
The toast "Recorder v45 ready" confirms the new build is installed.
