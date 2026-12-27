# onyx-fixes-11 (replaces fixes-10; contains everything in it)

From your logs:
- xqa.io: the session adopted a box that was ALREADY on screen when you tapped (a 4-line tips box, "POPUP detected: rows=4" 80 ms after the tap, before the
  list opened), so every tap on the real list was "the dropdown control again". Boxes that were on screen at the tap and are far from the control (> 120 px)
  are no longer taken as the list the tap opens.
- tutorialspoint: Mobiscroll's trial watermark puts "TRIAL " in front of one option (wanted="TRIAL Movies, Music & Games"). It is now dropped when recording
  and ignored when matching rows on replay. The sheet's "Set" is pressed after the picks (fixes-10).
- Huawei (fixes-9 log): the new wheel code spent 14 rounds on its alignment geometry, then swipes did not move the wheel (cn stayed 1963 / 16). huawei.com
  now uses the old wheel code (fixes-10).

Logging: add the app's own tag to adb to see why a swipe / tap was refused:
  adb logcat -s AutoJS:D AndroidRuntime:E chromium:I AutomationEngine:D
