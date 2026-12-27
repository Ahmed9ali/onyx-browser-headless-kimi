# onyx-fixes-8 (on top of fixes-7). Recorder is now v46.

From your adb logs:
- xqa.io: "IGNORED: the dropdown control again (same step)" for every option tap. The list is drawn INSIDE the control's wrapper (<div class=relative>), so every row counted as the control. A tap inside the detected popup now wins over the control (dropdown.js, Session.owner).
- tutorialspoint: the opener (<input> "Please select...") was never a dropdown candidate (session=none), so the first row tap started a session on the drum itself. Inputs that say "Please select / Choose / Pick" or sit in a select-like wrapper are now candidates; the Cancel / Set layer around the drum is part of the popup (Set is no longer a step).
- ourbit: "CAPTURED input Referral Code (Optional) target=span": the tap on the caption was attributed to the collapsed box. A tap on the caption of a box that is not on screen is now remembered as the opener click and the box becomes the next step.
- Huawei (replay): the check after reaching the year compared the date text, which no longer follows the wheel, so the step looped until its deadline. It now judges the way the loop does, and the tap + small drag that makes the page pick the row can run.
- Replay now logs "WebConsole: [run] ..." lines (fill and every wheel round) so the next Huawei log shows what the wheel did.

NOT in these files (no Kotlin source in the zip): crash on Run right after Save (demo.testautomationtv) and Pause -> Resume restarting. See the chat message for what to send.
