# Whats-Krdrx Telegram AI Developer

Telegram is the remote command interface. Cloudflare Workers validates the Telegram sender and dispatches a repository event. Gemini CLI runs on a GitHub-hosted Actions runner. Gradle tests and APK builds remain on GitHub Actions.

## Commands

- /start or /help
- /status
- /ask <question>
- /analyze <instruction>
- /fix <bug or change request>
- /test
- /build

AI edits are restricted to app/src/. A fix creates a separate branch and a draft pull request. It never merges automatically.

## 1. Create Telegram bot

1. Open @BotFather in Telegram.
2. Run /newbot and follow the prompts.
3. Save the bot token privately.
4. Obtain your numeric Telegram user ID using a trusted method.

## 2. Configure GitHub secrets

In repository Settings > Secrets and variables > Actions, add:

- GEMINI_API_KEY: key from Google AI Studio.
- TELEGRAM_BOT_TOKEN: token from BotFather.

Optional repository variable:

- GEMINI_MODEL: model available to the API key, default gemini-3.8-flash.

The workflow uses GITHUB_TOKEN with contents: write and pull-requests: write for branch push and draft PR creation. In repository Settings > Actions > General, allow GitHub Actions to create and approve pull requests. Keep workflow permissions restricted to the permissions declared in the workflow.

## 3. Deploy Cloudflare Worker without Termux

1. Open Cloudflare Dashboard > Workers & Pages.
2. Create a Worker and choose the online code editor.
3. Copy the complete contents of telegram-worker/src/index.js into the editor.
4. Deploy the Worker.
5. Open Worker Settings > Variables and Secrets.
6. Add these plain-text variables:
   - GITHUB_OWNER = midasoversea
   - GITHUB_REPO = Whats-Krdrx
   - TARGET_BRANCH = openclaw/archive-v6-migration
7. Add these encrypted secrets:
   - TELEGRAM_BOT_TOKEN
   - TELEGRAM_WEBHOOK_SECRET
   - AUTHORIZED_TELEGRAM_USER_ID
   - GITHUB_DISPATCH_TOKEN

Create GITHUB_DISPATCH_TOKEN as a fine-grained GitHub token limited to this repository. Grant Contents: read and write, plus Actions: read for /status. It creates repository_dispatch events and reads Actions status.

Use the Worker URL shown by Cloudflare in the next step. No terminal or Termux is required for this dashboard deployment.

The workflow file must first be merged into the repository default branch because repository_dispatch workflows are loaded from the default branch. The Worker TARGET_BRANCH variable selects the branch that the agent will check out and modify.

## 4. Register webhook

After deployment, register the Worker URL with Telegram:

    curl -X POST "https://api.telegram.org/bot<TELEGRAM_BOT_TOKEN>/setWebhook" \
      -d "url=https://<WORKER_SUBDOMAIN>.workers.dev" \
      -d "secret_token=<TELEGRAM_WEBHOOK_SECRET>" \
      -d 'allowed_updates=["message"]'

Use the same secret value in Cloudflare Worker secrets. Never paste bot tokens or API keys into Telegram chats or source files.

## 5. Test

1. Send /start.
2. Send /status.
3. Send /analyze review the notification archive implementation.
4. Send /test.
5. Send /build.
6. Only after reviewing the first results, test /fix.

## Security notes

- The Worker accepts only private messages from AUTHORIZED_TELEGRAM_USER_ID.
- Do not expose Worker secrets or GitHub tokens.
- AI changes are restricted to app/src/ and go to a draft PR.
- Review every diff and test result before merging.
- Gemini API free-tier availability, model access, and quotas depend on the Google AI Studio account.
- GitHub-hosted Actions minutes and artifact retention depend on the repository plan.
