# onyx-fixes-6 (changes on top of onyx-fixes-5; files: automation_recorder.js, automation_executor.js)

1. mrd.com country code: the search box that opens with the list is no longer recorded as step 2 (recorder, v42 focus rule).
2. ourbit referral code: replay opens a collapsed section ("Referral Code (Optional) v") when the field is not on the page (executor, fill).
3. Huawei DOB wheels: no injected-touch probe on huawei.com, real finger only (executor, chooseWheel).
4. xqa.io iframe inside a shadow root: recorder and executor now find iframes inside shadow roots (recorder + executor).

NOT changed (need the "WebConsole:" log lines of the recording): tutorialspoint multi-select sheet, xqa.io grouped custom select, proleed Nationality "Text Input".
