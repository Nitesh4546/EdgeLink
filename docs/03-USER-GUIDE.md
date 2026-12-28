# 03 — User Guide

This guide walks through setting up **EdgeLink** and running your first local AI chat from your laptop.

## 1. Prepare & Install EdgeLink
1. **Android:** Install the EdgeLink APK (`com.edgelink.app`) — see [04 — Android Setup](04-ANDROID-SETUP.md). Open **EdgeLink** once and accept the onboarding notice.
2. **Phone USB Debugging:** On your Android device, enable **Developer options** and turn on **USB debugging**.
3. **Desktop:** Launch **EdgeLink** (`com.edgelink.desktop`) — see [05 — Desktop Setup](05-DESKTOP-SETUP.md).

## 2. Connect & Pair Over USB
1. Plug your phone into your laptop with a USB data cable. If the phone prompts **"Allow USB debugging?"**, tap **Allow**.
2. EdgeLink starts `ServerService` on the phone (or start it manually — see [04 — Android Setup](04-ANDROID-SETUP.md)). You will see an ongoing notification: `EdgeLink Server (Idle)` or `Pairing Request • Code <6-digit>`.
3. On Desktop, open **Connection**. The app automatically configures the USB tunnels and displays a pairing dialog showing the phone's device name and a **6-digit code**.
4. Verify the 6-digit code matches the phone's notification, then click **Allow** (check **Always allow** to trust this laptop across restarts).
5. The status chip in the top bar turns to **Connected**, and the phone notification updates to `EdgeLink Server (Connected)`.

## 3. Configure Hugging Face Token (Gated Models Only)
- Open-access models (such as `Qwen2.5-1.5B-Instruct`) download without a token.
- Gated models (such as **Gemma**) require a Hugging Face account:
  1. Accept the model's license terms on Hugging Face in your browser.
  2. In Desktop **Models**, paste your read-access `hf_...` token into **Hugging Face Token** and click **Save**.

## 4. Download & Load a Model
1. In Desktop **Home**, click **AI Chat** (or open **Models** from the left rail).
2. Click **Download** on a model. **The phone itself downloads the model file**, so ensure the phone has Wi-Fi or mobile data enabled. Progress updates live in the card.
   - If the phone has no internet, EdgeLink displays: `"No internet connection on your mobile..."`.
   - If you haven't accepted a gated model's license, Desktop links you to the model page on Hugging Face to accept it first.
3. Once downloaded, click **Load**.
   - EdgeLink checks phone RAM and temperature before loading.
   - If RAM is tight, you will see an insufficient-memory notice with a **Load anyway** (`force`) option (expect slower performance).

## 5. Chat & Prompt Lab
- **AI Chat (`Chat` tab):**
  - Type your message and press `Enter` (`Shift+Enter` for a new line).
  - While the model prepares and streams, click **Stop** at any time to cancel generation; partial text is saved.
  - Click the **Settings** icon in Chat to adjust `temperature`, `topK`, `topP`, `maxTokens`, and `systemPrompt`, or click **New chat** / **Reset** to clear native conversation state.
  - After a reply completes, its thinking and total response time appear beside the **Copy** and **Regenerate** buttons.
- **Prompt Lab:** Open from **Home** for single-turn prompt templates and testing.
- **Cross-Device Continuation:**
  - Any `AI Chat` conversation started on Desktop appears in Android's **Chat history** drawer/screen; tap **Continue chat** on the phone to resume it there.
  - Conversations started on the phone in `AI Chat` sync back to Desktop's chat sidebar on reconnect/sync.

## 6. Re-pairing & Reconnecting
- If you unplug the cable, the session token is cleared immediately and Desktop enters read-only offline cache mode. Replugging re-establishes tunnels and auto-pairs if **Always allow** was enabled.
- If pairing stalls, click **Refresh ADB** on Desktop **Connection** or tap **Re-pair** on the phone.
- To revoke trust, click **Forget** next to the device in Desktop **Connection**.
