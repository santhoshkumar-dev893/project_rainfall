# Customer 360 (decoupled)

Customer 360 is a self-configuring Zoho CRM extension. On install, an admin runs a scan; the
auto-mapper reads the org's modules and fields (no records), works out the business domain, and
proposes a **domain pack**: which module is the customer, which modules are their holdings, what goes
on the timeline, what to mask and how to label it. Once the admin approves it, the widget shows a
Customer 360 built from that pack. No domain-specific code exists anywhere.

```
Zoho CRM org (tenant = org ID)
  ├─ setup.html (admin)   POST /api/v1/tenants/{org}/setup/scan     -> proposed DomainPack + reasons
  │                       POST /api/v1/tenants/{org}/setup/approve  -> pack goes live
  └─ widget.html (users)  GET  /api/v1/tenants/{org}/ui-config      -> labels + panels from the pack
                          GET  /api/v1/tenants/{org}/customers/{id}/360   (id of an Account or a Contact record)
        ▼
Spring Boot engine on Catalyst AppSail (backend)
  setup/   SchemaScanner -> DomainDetector -> AutoMapper -> DomainPack (PROPOSED)
  pack/    PackStore (in memory now; Catalyst NoSQL next)
  engine/  Customer360Engine follows the APPROVED pack, masks on the server
  zoho/    CrmClient (records + metadata), server-side OAuth
```

## Company or person view
The customer is an individual by default: the scan proposes **Contacts** when records with an amount (loans,
policies, deals) link to them. It proposes **Accounts** only when contacts have no such records, or when the
loans or policies link to Accounts and not to Contacts. The admin can switch with
`SET_CUSTOMER_MODULE`, which clears the header fields and re-points the scanned sources.

For a company:
- holdings come from the Account's related lists, or from a module's lookup to Accounts;
- calls, meetings and tasks are queried by `What_Id` (COQL), cases by their Account lookup or related list;
  activities attached only to a contact or a deal of the company are not included;
- the header shows name, industry, segment, owner, phone and email, only when present;
- the company's contacts are their own panel (the `contacts` array of the 360 JSON), with the same masking.

## KPI tiles and charts

The 360 response's `insights` holds a tile per holding source (records and the sum of its value field), a tile for
policies or renewals falling due in 60 days, and up to three charts: amounts by source, records by status or type,
and activity over the last 12 months. They are computed from rows already fetched, so they add no Zoho calls.
Amounts are never added across sources or currencies, nothing is derived from a masked field, and a source that
could not be read or was cut off is labelled instead of counted as zero. Restart the engine and publish again to
get the panel on an existing setup.

### Which chart or table is shown

`engine/ChartPlanner.java` picks the kind from the shape of each data source, with fixed rules and no I/O. Each
chart in `insights.charts` keeps its id, title, unit, state and points, and now also carries `kind`, a short `why`,
a `fallback` kind and, for a table, its named `columns`. At most four are planned for one screen.

| The data | Shown as |
| --- | --- |
| One value, or one category | `kpi`: a tile (the chart says `NOT_ENOUGH`, nothing is drawn twice) |
| 2 to 6 categories of one measure, none negative, total above zero | `donut` (fallback `bar`) |
| 2 to 6 categories with a negative or a zero total | `bar` |
| 7 or more categories | `bar` of the top 6 plus "Other" (never more than 10 plus "Other") |
| Fewer than 3 records, or most of the total in "Other" | `table` with named columns |
| Values over 3 to 5 time buckets | `column` (fallback `table`) |
| Values over 6 or more time buckets | `line` (fallback `table`) |
| Fewer than 3 time buckets | `table` |
| One value per source, 2 or more | `bar`, side by side; never a donut, never an "Other", cut at 10 |
| Several currencies, a masked field, a source that failed or was refused | No chart; the state says why |

Amounts are never charted or added across currencies or across sources, and a masked field is never charted or
tabulated. The widget draws `donut`, `bar`, `column`, `line` (SVG, no libraries) and `table`; an older response with
only `bar` and `column` still renders, and a donut that could not be drawn honestly is drawn as bars.

`engine/ChartSpecValidator.java` is the check for a layout proposed from outside (the AI step, see "AI layout suggestions").
It takes the proposal (kind, source id, fields, measure, series, categories), the same statistics and the pack's
mapped, non-masked fields, and returns accepted or rejected with a reason per proposal. It rejects an unknown kind,
a source or field not in the pack, a masked field, too many series or slices, a donut on negative, zero-total or
mixed-currency data, a column or line without enough time buckets, a chart with no data behind it, and anything
past the cap. It makes no AI call and no network call, and a rejected proposal falls back to the planner's rules.
Counts are taken from the statistics, not from the proposal, and a named measure is judged against that measure's
statistics (no measure means the record count). A donut is accepted only for categories of one measure. The
cross-source amounts chart and the all-sources activity chart use source id `*`, which a proposal cannot name, so
only per-source charts (such as records by status or type) can be proposed.

## AI layout suggestions (optional, advisory, not yet tested against a live endpoint)

At scan time the server can ask a language model (GLM-4.7-Flash on Catalyst QuickML LLM Serving) which chart or table
suits each mapped source. It is advisory: the model proposes, the rules and the validator check, an admin accepts, and
the rules stay the fallback. With AI off (the default), or on any failure, everything works exactly as without it.

**Status.** Built and tested only against a fake model and a local stub HTTP server. It has not been called against a
live QuickML endpoint, so the request and reply shapes below are taken from the console's sample, not from a real run.

**What is sent** (one prompt per scan): module and field API names of the sources the pack mapped, field types, how
many options a picklist has (a number), whether the org's currency is single or mixed, which concepts the pack mapped
(loans, policies, ...), and the domain name. Names are cleaned to printable characters, cut at 80 characters and put in
a JSON data block; the fixed instruction tells the model that names are data and never instructions.

**What is never sent:** record values, picklist option text, field labels, customer ids, masked fields (the pack's masks,
Zoho's own masking, identifier-like names such as account or policy numbers, email and phone fields, and fields Zoho's AI
governance keeps from external models), and the masked reference field of a holding. The scan reads no records, so there
are no record counts or distinct-value counts either; the prompt carries only what the schema scan already knows.

**Settings** (environment variables; the advisor is on only when `C360_AI_ENABLED=true` and every needed one is set,
otherwise nothing is ever sent):

| Variable | Meaning | Secret |
|---|---|---|
| C360_AI_ENABLED | `true` to turn it on (default `false`) | no |
| C360_QUICKML_URL | the endpoint's generate URL; https only, no user info, host must end in a Zoho domain (.zoho.com, .zoho.in, .zoho.eu, .zoho.com.au, .zoho.jp, .zoho.sa, .zohocloud.ca, .zoho.com.cn), never redirected | no |
| C360_QUICKML_ENVIRONMENT | `Development` (default) or `Production` | no |
| C360_QUICKML_CATALYST_ORG | the Catalyst org id sent as `CATALYST-ORG` | no |
| C360_QUICKML_ENDPOINT_KEY | sent as `x-quickml-endpoint-key` | yes |
| C360_QUICKML_CLIENT_ID | Self Client id | no |
| C360_QUICKML_CLIENT_SECRET | Self Client secret | yes |
| C360_QUICKML_REFRESH_TOKEN | Self Client refresh token for the QuickML scope; exchanged at `ZOHO_ACCOUNTS_URL/oauth/v2/token` and cached until a minute before it expires | yes |

Set the secrets as Catalyst secrets or in a local `.env`; only the two non-secret names with safe defaults are listed in
`app-config.example.json`. The request is one `POST` of `{"prompt": "..."}` with the headers `Content-Type`,
`Authorization: Zoho-oauthtoken <access token>`, `Environment`, `x-quickml-endpoint-key` and `CATALYST-ORG`; the text is
read from `data[0].data`. The endpoint's saved configuration fixes the system instructions, temperature and token
limit, so the call carries only the prompt. The URL comes from configuration only, never from a request.

**Flow.** `AiBriefBuilder` builds the prompt, `QuickMlAdvisor` calls the model, `AiProposalParser` reads the reply
strictly (one code fence stripped; at most 8 proposals, 4 fields each, names up to 80 characters, a reply up to 20,000
characters; unknown kinds, unknown keys and anything off-schema are dropped), and each proposal is judged by
`ChartSpecValidator` against the pack. The draft view (`GET /setup/draft`) gains `aiSuggestions`:
`{state: off|ok|failed|skipped, generatedAt, accepted: [{id, proposal, verdict}], rejected: [{proposal, reason}], note}`.
A proposal is accepted at scan time when it names a known kind, a source of the pack and mapped, unmasked fields; the
statistics part of the check (donut slices, time buckets, mixed currency) runs when a chart is drawn, because no record
is read at scan time.

**Accepting.** The override op `{"op": "ACCEPT_CHART_HINT", "suggestionId": "<id>"}` stores one accepted suggestion as a
chart hint in the draft's effective pack (`layout.chartHints`, at most 4). The server resolves the id itself and ignores
any hint a client sends, and it checks the suggestion again against the draft. A hint changes nothing until the draft is
published. At view time a hint is used only if `ChartSpecValidator` passes it against the live statistics; then the
chart of that source takes the hinted kind (a donut, bar or table), or one more chart is added for another source (at
most four charts in all). Otherwise the rules decide. Only a status or type field of a holding source, counted by record,
has statistics today, so a hint for a time chart or a timeline source is rejected at view time and the rules decide.
Publish (and the validate call) reject a hint that names a source or field not in the pack, a masked field or an
unknown kind. `GET /ui-config` never returns `chartHints`.

**Failure behaviour.** The call has a timeout (`timeout-ms`, default 8000, never more than 10000). An org gets at most 20
calls per UTC day (`daily-cap`). After 3 failures in a row (`breaker-failures`) all calls pause for 10 minutes
(`breaker-pause-seconds`); one failure after the pause pauses them again. A timeout, an error, a refusal, a garbage reply
or any exception gives `aiSuggestions.state = "failed"` (or `skipped` for the cap and the pause) and leaves the scan,
the draft, the validation and the pack exactly as without AI. The scan still respects its own cooldown, and the model is
called once per scan.

**Logging.** Only tenant, sizes, counts, latency and the error kind are logged. The prompt, the reply, the endpoint
key, the token and the Self Client secret are never logged and never put in an error message.

## Domain templates
`setup/DomainTemplates.java` holds the banking (accounts, loans, cards, deposits, applications) and insurance
(policies, claims, premiums, renewals) vocabularies. A module matches a concept by the words in its name and its
fields' names and types, so custom module names work. A concept decides the order, whether the source starts
switched on (applications and premiums start off) and which amount and reference fields to prefer. A weak or tied
match leaves the module generic. The setup editor shows the match per source. A module needs a currency field to
be a holding. Other domains have no templates.

## Security model
- **Every API call needs a Zoho sign-in.** Inside CRM the widget calls the engine through the Zoho CRM
  connection `c360engine`, which is meant to add the signed-in user's own Zoho token. Whether Zoho sends that user's token or the connecting admin's is not verified yet (see `docs/LIVE-TEST.md`, Step D); if it is the admin's, the engine cannot tell users apart. The engine asks Zoho who owns
  the token (`/users?type=CurrentUser`, `/org`), and the org id in the URL must be that org. No token: 401.
  Another org's id: 403.
- **The engine reads CRM with the caller's own token**, so a user only ever sees what Zoho already lets
  them see, in their own org. Production needs no Zoho secret at all.
- **Setup (scan, approve) is for CRM administrators only** (Zoho profile "Administrator"). An approved
  pack can add masking but never remove what the scan masked. One scan per org per minute; the pack store
  holds at most 1000 orgs.
- **Local dev mode** (`run-local.sh`): calls from your own machine without a token act as an admin of
  `C360_DEV_ORG`, using the refresh token in `backend/.env`. Off by default, ignored for proxied or remote
  calls, and the app refuses to start with it on Catalyst.
- Still to verify on the live CRM: the connection setup and the exact shape of its response
  (`widget.html`, `setup.html`).

## Backend
Needs Java 21 and Maven.

```
cd backend
mvn test            # no Zoho access needed
mvn package         # target/customer-360-api.jar
```

Environment variables. On Catalyst they go in `app-config.json` (see below), because a CLI redeploy replaces any variables set only in the Console:

| Variable | Where | Example |
|---|---|---|
| ZOHO_ACCOUNTS_URL | everywhere | https://accounts.zoho.com for the US data center; the code default is the India one, https://accounts.zoho.in |
| ZOHO_API_BASE | everywhere | https://www.zohoapis.com/crm/v8 for the US; the code default is https://www.zohoapis.in/crm/v8 |
| C360_ALLOWED_ORIGINS | everywhere | origins the widget is served from (CORS), for example `https://*.zoho.com,https://*.zohoplatform.com` for the US |
| ZOHO_CLIENT_ID / _SECRET / _REFRESH_TOKEN | local `.env` only | Self Client, read-only scopes |
| C360_DEV_ORG | local `.env` only | your CRM org id |
| C360_AI_ENABLED | everywhere | `false` (default); `true` turns AI layout suggestions on, see below |
| C360_QUICKML_ENVIRONMENT | everywhere | `Development` (default) or `Production` |
| C360_QUICKML_URL, _ENDPOINT_KEY, _CATALYST_ORG, _CLIENT_ID, _CLIENT_SECRET, _REFRESH_TOKEN | Catalyst secrets / local `.env` only | AI settings, see below; never put these in `app-config.example.json` |

Run locally: fill `backend/.env` from `.env.example`, then `./run-local.sh` (dev mode) and
`./scan.sh <ORG> <recordId>` to scan, approve and fetch one 360.

### Getting the refresh token (once)
Only for local dev mode. A deployed engine needs no refresh token. Use the console and accounts host of your data
center: `.com` for the US, `.in` for India. The token, client and URLs must all come from the same one.
1. api-console.zoho.com (US) or api-console.zoho.in (India) -> Add Client -> Self Client.
2. Generate Code with scope `ZohoCRM.modules.READ,ZohoCRM.settings.READ,ZohoCRM.users.READ,ZohoCRM.org.READ,ZohoCRM.coql.READ` (all read-only).
3. Exchange it within its validity window:
   `curl -X POST "https://accounts.zoho.com/oauth/v2/token" -d grant_type=authorization_code -d client_id=... -d client_secret=... -d code=...`
   (use `accounts.zoho.in` for India) and keep the `refresh_token` from the response.

### Deploy to Catalyst AppSail
The example config is set for the US data center. For another data center change the three Zoho URLs in it.
A deployed engine needs no Zoho secret: the widget calls it through a CRM connection that carries a token.
1. `npm i -g zcatalyst-cli`, `catalyst login`, then in `backend/` run `catalyst init` and pick your Catalyst project.
2. `catalyst appsail:add` (stack Java 21, build path `./dist`). This creates `app-config.json`.
3. Copy the contents of `app-config.example.json` into `app-config.json`. `app-config.json` is in `.gitignore`, so
   anything you add to it never gets committed. The AI settings stay off until the AI step is tested.
4. Test locally first: `catalyst serve`, then hit `/actuator/health`. The customer routes need a Zoho sign-in (see Security model).
5. `catalyst deploy appsail --name customer-360-api -ni` (the predeploy script builds the jar into `dist/`). The `-ni` flag is not confirmed on the Catalyst pages I could open; if the CLI rejects it, drop it.
6. Check the Development URL, and promote to Production only after that.

Notes: the app reads `X_ZOHO_CATALYST_LISTEN_PORT` (set by AppSail) and starts in about 4 seconds, inside AppSail's 10-second limit.
`catalyst_auth` stays `false` because the API is called from the CRM widget, not by Catalyst-authenticated users.

## Setup API (admin only)
All routes are under `/api/v1/tenants/{org}`, need a Zoho sign-in from a CRM administrator of that org, and
return errors as ProblemDetail JSON. Configuration is versioned: a scan makes a **draft**, an admin adds typed
**overrides**, and **publish** turns the draft into an immutable **version** that goes live. The live pack is
never touched by a scan, an override or a discard.

| Route | What it does |
|---|---|
| `POST /setup/scan` | Scan the org (one per minute). Returns the generated DomainPack and stores it as the draft, plus a schema snapshot. Overrides already made are kept. |
| `GET /setup/draft` | `{revision, domain, confidence, pack, overrides, schema, validation, sources, maskFloor, liveVersion}`. `pack` is the effective draft (generated + overrides). `schema` holds `modules`, `customerRelatedLists` and `customerCandidates`. `sources` includes disabled ones. 409 when there is no draft. |
| `PATCH` or `POST /setup/draft/overrides` | Body `{revision, ops:[...]}`. The ops are appended to the draft's override list and the new draft is returned. 409 if `revision` is stale; 400 for an unknown op or source. |
| `POST /setup/draft/validate` | `{ok, errors:[{where,message}], warnings:[...]}` |
| `POST /setup/draft/publish` | Body `{revision, note}`. 200 `{version, publishedAt, publishedBy}`; 422 with the validation list in the `validation` property if invalid; 409 if stale. |
| `DELETE` or `POST /setup/draft/discard` | 204. Drops the draft only. |
| `GET /setup/versions` | Published versions, newest first, with `active`. |
| `POST /setup/versions/{v}/activate` | Rollback or roll forward. 422 if the version fails today's checks or would loosen the live masks; 404 for an unknown version. |
| `GET /setup/audit?limit=50` | Newest first: `{at, actor, action, detail}` with action `SCAN`, `OVERRIDE`, `PUBLISH`, `ACTIVATE` or `DISCARD`. |
| `GET /setup/pack`, `POST /setup/approve` | Legacy. `approve` validates, then publishes (its masks are still the union of the draft's and the edit's). |

`GET /ui-config` also returns `configVersion`, the live version number.

**Draft view, AI (additive).** `GET /setup/draft` and the override response also carry `aiSuggestions` (see "AI layout
suggestions"); it reads `{"state": "off", ...}` when AI is off. The override op `ACCEPT_CHART_HINT` takes a
`suggestionId`; `REMOVE_CHART_HINT` takes one back out of the draft. The setup screen lists the draft's chosen charts
from `pack.layout.chartHints`, so one can always be removed.

**Customer 360 response, `profile.fields` (additive).** `GET /customers/{id}/360` and the draft preview now also carry
`profile.fields`: a list of `{key, label, value, group, type, masked}` built from the customer record's own fields, read
from the CRM's field list at request time (so any org's fields appear without a setup step). Noise and unsupported types
(system times, owners of the record, images, files, sub-forms), empty values and invisible fields are left out. At most 30
fields are sent, each value at most 200 characters (a longer one ends in "…"), and at most 50 field names are asked of
Zoho. A field is masked when the pack masks it or the mask floor does (identifier names, email and phone types, Zoho
masking). A masked text keeps its last four characters (or a masked email); a masked date, number, amount, yes/no or
long text is sent as `value: null` with `masked: true`. A date written as text in a masked header field (for example a
masked field mapped to `segment`) is now also withheld. If the field list cannot be read, `profile.fields` is `[]` and the
rest of the profile loads as before. All existing fields are unchanged.

The widget (`widget/app/customer-360.js`) renders one screen from this response: a header, then tabs. A tab or card is
shown only when its data exists: Overview (KPI tiles, donut, bar, column, line or table charts, holdings summary), Profile (grouped
`profile.fields`), the holdings tab, History, and Related contacts (company customers only). A source that failed or was
refused keeps its tab and says so. Role views and actions are not part of it yet.

Override ops: `DISABLE_SOURCE`, `ENABLE_SOURCE`, `SET_FIELD` (role `nameField|valueField|statusField|typeField|refField|timeField|summaryField|kindField`),
`SET_LABEL`, `SET_CUSTOMER_FIELD` (role `displayName|organisation|segment|email|phone|industry|owner`), `SET_CUSTOMER_MODULE`
(clears the customer fields so they are picked again, and re-points the scanned sources at the new module), `ADD_HOLDING`, `ADD_TIMELINE`, `ADD_MASK`, `REMOVE_MASK`,
`ACCEPT_CHART_HINT` (`suggestionId` of an accepted AI suggestion), `REMOVE_CHART_HINT` (the same `suggestionId`; nothing happens if that chart is not in the draft, a malformed id is a 400).
The contacts source also takes `SET_FIELD` (role `nameField|emailField|phoneField|roleField`), `SET_LABEL` and enable or disable.
A source id is `module|relatedList` (the related list may be `lookup:<Field>`). An override whose target is gone
after a re-scan is kept and shown as a warning.

Validation rules: every module and field exists in the latest scan; the value field is currency, number or a
numeric formula; the time field is a date or datetime; related list paths exist; the customer module has a
display name field. **Mask floor:** the generated draft's masked fields plus the email and phone fields of the
customer and holding modules (typed email or phone, masked in Zoho, or named like an account number, policy number,
card number and the like, also for modules the admin adds). No override, rollback or legacy approve can remove one,
and a floor field can only be used as a `refField`. A `REMOVE_MASK` on a floor field is reported as an error and
the field stays masked in the effective draft and in the preview. **Published masks can only tighten in this
release:** publish, rollback and legacy approve all treat the live version's masks as part of the floor, so a draft
that drops one cannot be published (a confirmed loosening flow is a later increment). A number cannot be masked,
so masking a holding's value field is a validation error.

Publishing records the draft revision on HEAD in the same compare-and-set that moves HEAD, so one draft revision
cannot go live twice, even with two publishers at once (the second gets 409).

Storage: `ConfigStore` (in memory now, Catalyst NoSQL next) keeps versions create-only, moves a HEAD pointer by
compare-and-set on its revision (publish = write the version, then set HEAD), and appends audit entries under
unique time + uuid keys.

## Widget
1. `npm i -g zoho-extension-toolkit`, then `zet init` (Zoho CRM) and copy `widget/app/*` into the generated `app/` folder.
2. Set `api-base` in `widget.html` to the AppSail URL.
3. `zet run` to test locally, `zet pack` to build the zip, then upload it in CRM: Setup -> Developer Hub -> Widgets, and place it on the Accounts or Contacts detail page, matching the published customer module.

## Adding a new domain
Nothing to code for a typical org: the scan maps it. To teach the detector a new domain, add its
vocabulary to `DomainDetector.VOCAB` and its wording to `Layouts.WORDS`; add concepts to `DomainTemplates`.

## Still to do
- Store packs in Catalyst NoSQL instead of memory (they are lost on restart today).
- Per-tenant OAuth: each installing org gets its own token (today one org's token from app-config.json).
- Verify the tenant from a signed token, and allow setup endpoints for CRM admins only.
- Admin editing of the proposal (the approve endpoint already accepts an edited pack).
- AI layout suggestions: test against a live QuickML endpoint, then the admin approval screen (phase 5) and storing suggestions and
  hints beyond memory (phase 6). Suggestions are kept in memory per org and are lost on restart; accepted hints are kept with the draft.
- Package as a Zoho Marketplace extension (Zoho Developer Console / Sigma).
