# TypoPet Accessibility Service - Open Source

This repository contains the open-source accessibility service code used in [TypoPet](https://play.google.com/store/apps/details?id=com.bluetag.typopet) to demonstrate our commitment to user privacy and transparency.

## Why We Open-Sourced This

Some users have expressed concerns that our accessibility service might function as a keylogger. We're publishing this code to prove that **TypoPet only counts keystrokes - it never reads, stores, or transmits the actual text you type.**

## What This Code Does ✅

- **Counts keystrokes** (number only, e.g., `totalTypingCount = 1523`)
- **Skips password fields** completely (see line 165-169)
- **Triggers pet animations** when you type
- **Tracks which app** you're typing in (package name only, e.g., `com.kakao.talk`)

## What This Code Does NOT Do ❌

- ❌ Read or store actual text content
- ❌ Capture passwords or sensitive input
- ❌ Send any typed characters to servers
- ❌ Log keystrokes or key codes
- ❌ Access clipboard content

## Key Security Features

### 1. Password Field Protection (Line 165-169)
```kotlin
// Skip password fields for security
if (event.isPassword) {
    Log.e(TAG, "SKIPPED: Password field")
    return
}
```

### 2. Only Count is Stored
The only data sent to our server is:
- `typingCount`: A number (e.g., 1523)
- `packageName`: App identifier (e.g., "com.kakao.talk")

### 3. No Text Access
We use `event.addedCount` (number of characters added) - **not** `event.getText()` (actual text content).

## Data Flow

```
User types "Hello" (5 keystrokes)
        ↓
AccessibilityService detects 5 TYPE_VIEW_TEXT_CHANGED events
        ↓
Counter increments: 1518 → 1519 → 1520 → 1521 → 1522 → 1523
        ↓
Pet animation plays
        ↓
Server receives: { "typingCount": 1523, "packageName": "com.kakao.talk" }
```

**What is NOT sent:** The word "Hello" or any actual text content.

## File Structure

- `TypingAccessibilityService.kt` - The complete accessibility service code

## Verification

You can verify our claims by:
1. Reading the source code in this repository
2. Using a network monitor to inspect data sent by TypoPet
3. Checking Android's accessibility service documentation

## Links

- [TypoPet on Google Play](https://play.google.com/store/apps/details?id=com.bluetag.typopet)
- [Privacy Policy](https://typopet.com/privacy)
- [Contact Us](mailto:support@typopet.com)

## License

This code is provided for transparency purposes. See [LICENSE](LICENSE) file for details.

---

**TypoPet** - Idle pets that live on your screen 🐾
