# onyx-fixes-9 (full source based). Contains: AutomationEngine.kt + the 3 JS files (recorder v46, dropdown, executor).

1. Pause -> Resume (AutomationEngine.kt): Resume used to start the script again from step 1, reload the page and take the NEXT dataset entry.
   Now each step records a ResumePoint (step, data entry, loop state, typed text). Resume continues at the interrupted step with the SAME entry and no reload.
   After a captcha pause it continues with the step after the captcha.
2. Run freeze / crash hardening (JS): the Cancel/Set sheet fallback added in fixes-7 asked the style of every element on the page, again and again while a
   run waited for a list. It now starts from the few Cancel/Set buttons and runs at most once per 400 ms. Other scans are bounded.
3. All fixes-8 changes (xqa owner order, tutorialspoint candidate + sheet root, ourbit caption tap, Huawei year check + [run] logs).
