# onyx-fixes-10  (replaces fixes-9; contains everything of fixes-9)

1. Huawei date wheels: huawei.com now runs the wheel code of your OLD build (copied unchanged, as a separate module OLDW in automation_executor.js).
   Other sites keep the new wheel code. Replay logs "[run] ..." lines are still written for the new code.
2. Picker sheets with Cancel / Set (tutorialspoint Mobiscroll): after the picks of a choice step the executor now presses the sheet's confirm button
   (new executor call "commitSheet"; AutomationEngine.runFieldValues). Before, the picks were never confirmed, so the control stayed empty and the step was skipped.
3. Dataset performance (the freeze when a freshly saved script is run): normalizeFieldKey/splitOrdinal no longer compile regexes and build ~30 lists per call;
   suggesting data groups runs off the main thread; the run screen's "unused left" is computed only when groups change.
4. Pause -> Resume continues at the interrupted step (from fixes-9).
