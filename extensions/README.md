# SurfWhack extensions

An extension is a single `.json` file in this folder. It describes a website (a JSON API or plain
web pages) so the app can show it as a source, with no app code written and no new APK.

In the app: **Menu → 🧩 Extensions** (behind the source PIN) lists every `.json` file in this folder
on the `main` branch. Pick one to **Install**, **Update** or **Remove** it. Once it's installed, it
shows up in **Menu → Source**, in **Menu → Manage sources**, and in Browse, the same as the built-in sources.

* Only `.json` files are read; this README is ignored.
* A file with a mistake is still listed, marked ⚠, with the reason.
* Raise `"version"` when you change a file, so the app offers an update to people who installed it.

Contents

1. [A first extension](#1-a-first-extension)
2. [Top-level settings](#2-top-level-settings)
3. [Feeds and requests](#3-feeds-and-requests)
4. [Fields](#4-fields)
5. [Reading JSON](#5-reading-json-type-json)
6. [Scraping HTML](#6-scraping-web-pages-type-html)
7. [Paging](#7-paging)
8. [Templates, variables and filters](#8-templates-variables-and-filters)
9. [Requests: POST, GraphQL, headers, steps](#9-requests-post-graphql-headers-steps)
10. [Detail pages: from a list to a playable file](#10-detail-pages)
11. [Albums and carousels: several media per result](#11-albums-and-carousels)
12. [Media headers (Referer and hotlink protection)](#12-media-headers)
13. [Rendering JavaScript pages](#13-rendering-javascript-pages)
14. [Groups (categories, boards, tags…)](#14-groups)
15. [Browse: forums and threads](#15-browse-forums-and-threads)
16. [Logging in](#16-logging-in)
17. [robots.txt, pacing, retries and hosts](#17-robotstxt-pacing-retries-and-hosts)
18. [Testing your file](#18-testing-your-file)
19. [Full HTML example](#19-full-html-example)

---

## 1. A first extension

```json
{
  "schema": 1,
  "id": "MYSITE",
  "name": "My Site",
  "type": "json",
  "baseUrl": "https://api.example.com",
  "feeds": {
    "explore": {
      "url": "/v1/media?page={page}",
      "paging": { "type": "page" },
      "items": "results",
      "fields": {
        "id": "id",
        "video": "files.mp4",
        "image": "files.jpg",
        "title": "caption"
      }
    }
  }
}
```

That's enough for an Explore feed. The rest of this README adds categories, creators, search,
Browse, and HTML pages. [`nasa.json`](nasa.json) is a complete working example.

## 2. Top-level settings

| Key | Needed | What it does |
|---|---|---|
| `schema` | – | `2` for files using the features added in schema 2 (detail pages, steps, POST, `@json:`, fallbacks…); `1` still works. A file asking for a newer schema than the app knows is shown as "needs a newer version of the app". |
| `id` | ✔ | 2–31 CAPITALS, digits or `_`, starting with a letter, e.g. `"NASA"`. It must never change: saved favourites use it. |
| `name` | ✔ | The name shown in the app. |
| `prefix` | – | 1–6 lower-case letters or digits followed by `:`, e.g. `"nasa:"`. Added to every item id so items from different sources never clash. Don't change it after release. Default: made from `id`. |
| `version` | – | A whole number. Raise it on every change. Default `1`. |
| `description` | – | Shown before installing. |
| `type` | – | `"json"` (an API) or `"html"` (web pages). Default `"json"`. |
| `baseUrl` | ✔ | `https://…`. Relative request URLs are resolved against it. |
| `hosts` | – | No longer needed: requests may go to any web host (e.g. a CDN serving the API's JSON). Kept for older files. |
| `robots` | – | `false` ignores the site's robots.txt. Use it for your own site when robots.txt is only there to keep search engines out. Default `true`. See [section 11](#17-robotstxt-pacing-retries-and-hosts). |
| `mediaHeaders` | – | Headers every media URL needs, e.g. `{"Referer": "https://example.org/"}`. See [section 12](#12-media-headers). |
| `detail` | – | Each item's own page, read when it's played. See [section 10](#10-detail-pages). |
| `login` | – | Lets people log in to the site. See [section 10](#16-logging-in). |
| `minIntervalMs` | – | The shortest gap between two requests to the site. Minimum 250, default 1000. Use 2000 or more for HTML sites. |
| `locked` | – | `true` (the default) means switching to this source needs the source PIN. Set `false` for family-friendly sources. |
| `followCreators` | – | Whether creators can be followed. Default `true`. |
| `headers` | – | Extra request headers, e.g. `{"Accept-Language": "en"}`. Never put API keys or passwords here: this folder is public. |
| `groupNoun` / `creatorNoun` | – | How the app names them, e.g. `"board"` and `"poster"`. Defaults: `category` and `creator`. |
| `groupLabel` / `creatorLabel` | – | How a group or creator is labelled. `{id}` and `{name}` are filled in, e.g. `"/{id}/"` or `"NASA {id}"`. |
| `sort` | – | The value of `{sort}` for each sort mode: `HOT`, `NEW`, `TOP_WEEK`, `TOP_MONTH`, `TOP_ALL`, and a fallback `default`. |

## 3. Feeds and requests

`feeds` holds up to four requests:

| Feed | Placeholders | Used for |
|---|---|---|
| `explore` ✔ | `{sort}` | Explore, the home feed |
| `group` | `{group}`, `{sort}` | a category, board or tag |
| `creator` | `{creator}`, `{sort}` | a creator page; also a thread when Browse lists threads |
| `search` | `{query}`, `{sort}` | Search |

Every request (feeds, `groups.list`, `groups.search`, `browse.threads`) has the same shape:

```json
{
  "url": "/path?x={group}&page={page}",
  "paging": { "type": "page", "start": 1, "maxPages": 50 },
  "items": "data.posts",
  "fields": { "id": "...", "...": "..." }
}
```

* `url` can be relative to `baseUrl`, or an absolute `https://` address on any host.
  Placeholders are URL-encoded. They are `{page}`, `{offset}`, `{cursor}`, `{group}`, `{creator}`, `{query}` and `{sort}`, plus [more variables](#8-templates-variables-and-filters).
* `items` finds the list of results. For JSON it's a [path](#5-reading-json-type-json). For HTML it's a CSS selector matching one element per result.
  A list of expressions is joined: `"items": ["div.post", "div.sticky"]` (in HTML, `"div.a, div.b"` works too).
  The results can also be JSON inside a page: `"items": "script#__NEXT_DATA__@json:props.pageProps.files"`.
* Responses are read as JSON or HTML by what they are. `"format": "json"` or `"html"` forces one. `type` is only the default.
* Requests can also be POSTs with a body, carry headers, run [steps](#9-requests-post-graphql-headers-steps) first, or be [rendered](#13-rendering-javascript-pages).
* `fields` maps each result to what the app needs; see the next section.
* `paging` is described in [section 7](#7-paging).

## 4. Fields

Media feeds need `id` and at least one of `video` or `image`, unless a [`detail` page](#10-detail-pages) provides them.

| Field | Meaning |
|---|---|
| `id` ✔ | The site's id for the item, unique within the site. |
| `kind` | Text containing `video` or `image` (any case). Anything else, e.g. `audio`, skips the item. Without `kind`, an item with a `video` URL is a video. |
| `video`, `videoSd` | The video URL (mp4 or HLS m3u8), and an optional smaller copy. |
| `image`, `imageSd` | The picture URL (jpg, png, webp or gif), and an optional smaller copy. |
| `thumb`, `poster` | Grid thumbnail and the still shown while a video loads. |
| `title` | Caption. |
| `creator`, `creatorName` | The creator's id (it opens the `creator` feed) and their display name. |
| `group` | The item's category id. |
| `width`, `height`, `duration`, `audio` | Numbers, plus `audio`: `true` or `false`. Optional hints. |

Group and thread requests need `id` plus `name` or `title`. They may also have `image` (a tile picture) and `meta` (a line under the name).

Each field value is one of these:

* **an expression**: a JSON path (`"data.0.title"`) or an HTML selector (`"h2 a@href"`). Either can be followed by `@json:path` or `@js:name` to read JSON inside it ([section 6](#6-scraping-web-pages-type-html)).
* **a template** containing `{…}`, where each `{expression|filter|filter}` is replaced:
  `"https://cdn.example.com/{id}/{file|url}.mp4"`
  * Placeholders can also be variables and other fields. Filters include `url`, `lower`, `base64`, `sha256`, `hmac_sha256:key` and arithmetic. See [section 8](#8-templates-variables-and-filters).
  * If any part of the template is missing, the field is missing (unless it uses `|default:…`).
* **a literal**, starting with `=`: `"kind": "=video"`;
* **an object with a regex**: `{"value": "<one of the above>", "regex": "…"}`. The regex's first group is kept (or the whole match if there's no group), and no match means the field is missing:

  ```json
  "id": { "value": "a.thread@href", "regex": "/thread/(\\d+)" }
  ```

  Remember JSON needs `\\` for each regex backslash. Other fields and templates can use the groups: `{$id.1}`, `{$id.2}`.
* **a list of fallbacks**: the first one with a value wins. Useful when a site has several layouts:

  ```json
  "video": ["video source@src", "a.dl@href", "@data-video", { "value": "script@js:file", "regex": "(https://[^\"]+)" }]
  ```

  An object can also hold a list: `{"value": ["a@href", "@data-url"], "regex": "…"}`.
* An object field can carry **`headers`** that its media URL needs: `"video": {"value": "video@src", "headers": {"Referer": "{pageUrl}"}}`. See [section 12](#12-media-headers).

## 5. Reading JSON (`"type": "json"`)

Paths are dot-separated keys and list indexes, starting at the response root (for `items`) or at one item (for `fields`):

```text
"collection.items"     → root.collection.items
"data.0.nasa_id"       → item.data[0].nasa_id
"links.0.href"
"$"                    → the root itself (when the response is a plain list, use "items": "$")
```

A missing key, a `null`, or an index out of range gives "missing". `items` can point to one object instead of a list.

## 6. Scraping web pages (`"type": "html"`)

`items` is a CSS selector ([Jsoup syntax](https://jsoup.org/cookbook/extracting-data/selector-syntax)); each match is one result. Fields are selectors *inside* that element:

| Field expression | Reads |
|---|---|
| `"h3"` | the text of the first `h3` inside the result |
| `"a.title@href"` | the `href` attribute of the first `a.title` |
| `"img@src"` | an image URL; `href`, `src`, `data-src`, `poster`, `content`, `data-href` and `data-url` are made absolute |
| `"@data-id"` | an attribute of the result element itself |
| `"."` | the result element's own text |
| `"video source@src"` | any CSS selector works, including `:nth-child`, `[attr=value]` and `>` |

`<script>` and `<style>` elements give their source code rather than (empty) text.

### JSON inside pages

Modern sites often ship their data inside the page:

| Expression | Reads |
|---|---|
| `"script#__NEXT_DATA__@json:props.pageProps.album.title"` | parses the element's text as JSON, then walks the path |
| `"@data-props@json:files.0.url"` | the same for an attribute |
| `"script@js:previewThumbUrls"` | finds `previewThumbUrls: [...]` or `previewThumbUrls = {...}` in the script and reads that value |
| `"script@js:player.sources.0.src"` | ...and walks into it |
| `"meta.json_blob@json:"` or `"…@json"` | the whole parsed value |

The same works in JSON responses when a value is itself a JSON string: `"payload@json:items"`.
JavaScript values may use single quotes or unquoted keys.

`@json:` and `@js:` also work in `items` (each array entry becomes a result, read with JSON paths) and in `paging.next`.

In HTML, `@json:` and `@js:` try **every** element the selector matches, in page order, and take the first that has the value. So `"script@js:flashvars.video_url"` finds `flashvars` whichever `<script>` it's in. The same goes for a field with a `regex` over a plain selector: `{"value": "script@html", "regex": "video_url:\\s*'([^']+)'"}` tries each script until one matches.

### When a page is built by JavaScript

If the content is missing from **View source** in a browser, look first for the site's JSON API (browser dev tools → Network) or JSON in the page (above). If there's neither, use [rendering](#13-rendering-javascript-pages).

Pages can be at most 8 MB. Redirects are followed (up to 5), and every hop is checked against robots.txt (unless `"robots": false`).

## 7. Paging

| `paging` | How the next page is found |
|---|---|
| none, or `{"type": "none"}` | a single page |
| `{"type": "page", "start": 1, "maxPages": 100}` | `{page}` counts up from `start` until a page has no results or `maxPages` is reached |
| `{"type": "offset", "start": 0, "step": 24}` | `{offset}` goes 0, 24, 48… (and `{page}` 1, 2, 3…) until a page has no results |
| `{"type": "cursor", "next": "meta.next_cursor"}` | `{cursor}` is `""` at first, then the value `next` reads from the last response (any expression: `"script#__NEXT_DATA__@json:props.nextOffset"` works too); stops when it's missing or empty |
| `{"type": "nextUrl", "next": "links.next"}` | JSON: the next page's full URL is at that path |
| `{"type": "nextUrl", "next": "a.next@href"}` | HTML: the next link found by that selector. Leave `next` out to auto-detect `rel="next"`, `.next` or a link saying "Next" / "›" / "»" |

## 8. Templates, variables and filters

Templates appear in URLs, bodies, headers and fields. `{name}` is replaced by, in this order:

1. **`$field`**: another field of the same result, e.g. `{$id}`. `{$id.1}` is group 1 of that field's regex, and `{$id.0}` the whole match.
2. **`^…`**: for [each](#11-albums-and-carousels) children, the enclosing result, e.g. `{^h1}`.
3. **a field by its plain name**: `{id}` is the result's `id` field, when it has one (inside that field's own definition, `{id}` means the expression `id` instead, so `"thumb": "{baseUrl}{thumb}"` still reads the data's `thumb`).
4. **variables**:

   | Variable | Value |
   |---|---|
   | `page`, `offset`, `cursor` | paging |
   | `group`, `creator`, `query`, `sort` | the feed's subject |
   | values a [step](#9-requests-post-graphql-headers-steps) `extract`ed | e.g. `{token}` |
   | `response.url` (also `pageUrl`), `response.status`, `response.header.content-type` | the response the result came from (lower-case header names) |
   | `baseUrl`, `now` (unix seconds), `nowms` | |
   | `token` | the login token, when logged in |
   | `id`, `detailUrl`, `title`, `creator` | on a [detail page](#10-detail-pages): the item being opened |

4. **an expression** on the result (JSON path or selector).

A variable wins over a same-named JSON key. Write `$.page` to read a key called `page`.

**Filters** go after `|`, and several can be chained: `{title|trim|lower|url}`.

| Filter | Does |
|---|---|
| `url` / `urldecode` | URL-encode / decode. Placeholders in request URLs are already encoded; use `raw` to stop that. |
| `raw` | (URLs) insert as-is |
| `lower`, `upper`, `trim` | |
| `replace:A:B` | replace every A with B |
| `base64`, `base64url`, `unbase64` | |
| `md5`, `sha1`, `sha256`, `hex` | hex digests / hex encoding |
| `hmac_sha1:KEY`, `hmac_sha256:KEY` | hex HMAC; KEY is text, a variable or `$field` |
| `add:N`, `sub:N`, `mul:N`, `div:N`, `mod:N`, `int` | arithmetic. N can be a variable or field too: `{page|sub:1|mul:24}` |
| `json` | as a quoted JSON string |
| `default:TEXT` | use TEXT if the value is missing or empty |
| `int`, `bool`, `jsonvalue` (last, in a JSON body) | make the whole value a number, true/false or parsed JSON instead of text |

Example of a simple signed URL:

```json
"video": "https://cdn.example.org/v/{$id}.mp4?t={now}&sig={$id|hmac_sha256:pubkey123}"
```

## 9. Requests: POST, GraphQL, headers, steps

Any request (a feed, `groups.*`, `browse.threads`, `detail`, a step) can have:

| Key | What it does |
|---|---|
| `method` | `GET` (default), or `POST`, `PUT`, `PATCH`, `DELETE`. A request with a `body` defaults to `POST`. |
| `body` | Text (a template), or a JSON object/array whose string values are templates |
| `bodyType` | `json` (default for objects), `form` (default for text; an object becomes form fields), `raw` |
| `headers` | Extra headers (templates), e.g. `{"Referer": "{baseUrl}/", "X-Requested-With": "XMLHttpRequest"}` |
| `steps` | Requests made first; see below |
| `render` | Load it in a browser view; see [section 13](#13-rendering-javascript-pages) |

A GraphQL search:

```json
"search": {
  "url": "/graphql",
  "body": {
    "query": "query($q: String!, $after: String) { search(q: $q, after: $after) { next items { id title video thumb } } }",
    "variables": { "q": "{query}", "after": "{cursor|default:}", "first": 24 }
  },
  "paging": { "type": "cursor", "next": "data.search.next" },
  "items": "data.search.items",
  "fields": { "id": "id", "title": "title", "video": "video", "thumb": "thumb" }
}
```

A form-style POST: `"body": "q={query|url}&page={page}", "bodyType": "form"`.

### Steps: getting a token first

`steps` run in order before the request. Each one's `extract` fields (read from its response) become variables for the next steps and the request:

```json
"group": {
  "steps": [
    { "url": "/album/{group}", "extract": { "token": "script#__NEXT_DATA__@json:props.token", "albumId": "@data-album-id" } }
  ],
  "url": "/api/files?album={albumId}&t={token}&page={page}",
  "paging": { "type": "page" },
  "items": "files",
  "fields": { "id": "id", "video": "url" }
}
```

If an `extract` field is missing, the feed shows an error that names it. Step results are reused for 10 minutes, so paging doesn't repeat them.

## 10. Detail pages

Many sites list items (videos, albums, search results) without the media URL. That's on each item's own page, often as a short-lived signed link. A `detail` block describes that page. It's read **per item**, **lazily**, and **cached**, and what it finds is **merged** into the listed item.

Put it inside a feed, so each feed can have its own:

```json
"feeds": {
  "explore": {
    "url": "/latest-updates/{page}/",
    "items": "div.item",
    "fields": {
      "id": "@data-id",
      "title": "strong.title",
      "image": "img@data-original"
    },
    "detail": {
      "url": "/videos/{id}/",
      "headers": { "Referer": "{baseUrl}/" },
      "fields": {
        "video": [
          "script@js:flashvars.video_alt_url",
          "script@js:flashvars.video_url",
          { "value": "script@html", "regex": "video_url:\\s*'([^']+)'" },
          "meta[property='og:video']@content"
        ],
        "poster": "script@js:flashvars.preview_url",
        "duration": "meta[property='video:duration']@content"
      },
      "lazy": true,
      "cacheTtl": "session"
    }
  }
}
```

Or put one `detail` at the top level of the file for every feed that has none of its own.

| Key | Default | Meaning |
|---|---|---|
| `url` | `"{$url}"` | The item's page. A template over the **listed item**: `{id}`, `{url}` or any field of the feed result (`{slug}`, `{$id.1}`...). Relative URLs are resolved against the listing page. |
| `headers` | – | Sent with the detail request. A `Referer` or `Origin` here is also sent with the item's video and pictures, unless [`mediaHeaders`](#12-media-headers) set their own. |
| `fields` | required | Needs `video` or `image`. Lists of alternatives are tried in order; the first that gives something wins. |
| `lazy` | `true` | `true`: nothing is fetched until the item is played (the next item's page is read in the background, so ▼ is instant). `false`: every item's page is read as soon as the feed loads (paced like any request; slower, but the grid has the real media). |
| `cacheTtl` | 1200 (20 min) | Seconds to keep what a page gave, or `"session"` until the app closes. Never longer than a signed link lasts: when the media URL has an expiry time (`?expires=`, `?e=`, `?exp=`... as a Unix time), the answer is dropped a minute before it. |
| `always` | `true` in a feed, `false` at the top level | `false`: only read the page for items whose listing has no `video`/`image`. |
| `mediaHeaders`, `steps`, `method`, `body`, `render`, `items` | – | As for any request. `items` picks the part of the page to read (default the whole page). |

**Merging.** Fields found on the detail page replace the listing's. Anything the page doesn't have keeps the listed value (title, thumbnail, creator...). If the page has no video or picture, the listing's picture stands; only an item with nothing at all shows an error.

**Variables** in the detail request's templates (headers, steps, body): `{id}`, `{url}` (also `{detailUrl}`), `{title}`, `{creator}`, `{thumb}`, `{poster}`, `{group}`, `{image}` or `{video}` (what the listing had), plus `{response.url}` / `{pageUrl}` for the detail page itself.

* `kind` is worked out from what's found. Before that, the grid goes by the listing.
* Favourites keep the detail page, not the link, so they still work later.
* **Steps vs detail.** [`steps`](#9-requests-post-graphql-headers-steps) run once per request to get something the request needs (a token). `detail` runs once per item to get something the item needs (its media URL).
* Pages that hide the link (e.g. a `function/0/...` URL that a player script decodes) aren't supported: the app doesn't run site JavaScript to decode links. Use an alternative field that gives a plain URL, or [`render`](#13-rendering-javascript-pages).

The chain "album page → its files → each file's page → a signed CDN link with a Referer" is:

* an album feed (or [Browse thread](#15-browse-forums-and-threads)) listing files with `id`, `url` and `thumb`;
* `detail` reading each file's page;
* [`mediaHeaders`](#12-media-headers) (or the detail's `Referer`) for the CDN.

## 11. Albums and carousels

When one result (a post, an album) holds several media, `each` turns it into one item per media:

```json
"explore": {
  "url": "/api/posts?page={page}",
  "paging": { "type": "page" },
  "items": "posts",
  "each": "media",
  "fields": {
    "id": "id",
    "image": "url",
    "title": "^title",
    "creator": "^author.name"
  }
}
```

* `each` is an expression on the result giving a list: a JSON array, or a CSS selector such as `"img.gallery"`.
* Fields are read from each child. If a child doesn't have a field, the result's value is used. `^expr` (or `{^expr}`) reads from the result explicitly.
* A child without its own `id` gets the result's id plus `#0`, `#1`…

## 12. Media headers

Many media hosts refuse requests without the right `Referer` (hotlink protection), or need an `Origin`, cookie or token header. These headers are sent by the player and image loader with that item's video, picture and thumbnail URLs:

* `mediaHeaders` at the top of the file applies to every item;
* `mediaHeaders` on a feed or on `detail` applies to its items;
* `headers` on a single field: `"video": {"value": "video@src", "headers": {"Referer": "{pageUrl}"}}`.

Values are templates, so `{pageUrl}` (the page the item came from), `{baseUrl}/`, `{$field}` and variables work. Headers are kept with favourites.

## 13. Rendering JavaScript pages

Some pages only get their content, or their media link, once their JavaScript runs ("Load more" buttons, links computed on the fly). `render` loads such a request in an invisible browser view first:

```json
"detail": {
  "url": "{$url}",
  "render": { "waitFor": "a.download", "click": "button.get-link", "clicks": 1, "then": "a.download[href^=http]", "timeoutMs": 20000 },
  "fields": { "video": "a.download@href" }
}
```

| Key | What it does |
|---|---|
| `waitFor` | wait until this selector exists (default: page loaded, plus 1 s) |
| `click` | then click this element… |
| `clicks` | …this many times (for "Load more"), stopping when it's gone |
| `then` | after clicking, wait for this selector |
| `timeoutMs` | give up after this long (2,000–60,000; default 20,000) |

`"render": true` just loads the page and waits.

The resulting HTML is then read like any page. Rendering is slow and heavy: use it only where nothing else works, ideally only in `detail`, which runs once per played item. The extension's details screen says that it renders. It's paced like other requests, and robots.txt applies unless `"robots": false`. The login cookies are passed to the browser view.

## 14. Groups

Groups are categories, boards, tags, subreddits and the like. They power the category picker, the group page, and Browse.

```json
"groups": {
  "static": [
    { "id": "cats", "name": "Cats", "image": "https://…/cats.jpg", "meta": "Purr" }
  ],
  "list":   { "url": "/categories", "items": "categories", "fields": { "id": "slug", "name": "title", "image": "icon" } },
  "search": { "url": "/categories?q={query}", "items": "categories", "fields": { "id": "slug", "name": "title" } }
}
```

* `static` is a fixed list. If `list` is also given, `static` becomes the "featured" row.
* `list` fetches every group, with paging if the site has it.
* `search` searches groups. Without it, the app filters the full list by name.

Opening a group runs `feeds.group` with `{group}` set to its `id`.

## 15. Browse: forums and threads

Without `browse`, **Menu → Browse** shows the groups as tiles, and each tile opens a gallery.

For forums, add `browse.threads`. Browse then becomes **groups → threads → gallery**:

```json
"browse": {
  "threads": {
    "url": "/forum/{group}?page={page}",
    "paging": { "type": "page", "maxPages": 20 },
    "items": "li.thread",
    "fields": {
      "id":    { "value": "a.title@href", "regex": "/thread/([\\w-]+)" },
      "title": "a.title",
      "image": "img.preview@src",
      "meta":  ".replies"
    }
  }
}
```

A thread opens the **`creator` feed** with `{creator}` = the thread id, so `feeds.creator` must load one thread's media. Set `"creatorNoun": "thread"` so the app calls it that. A group page in Browse also starts with an "▶ Everything in …" tile (the `group` feed), if you defined one.

## 16. Logging in

For sites with accounts, add `login`. When someone switches to the source and isn't logged in,
the app asks them to log in. It also asks when the app starts on that source. **Menu → 🔑** shows
who is logged in and logs out. Never put a username, password or key in the file: it's public.

### Username and password (`"type": "form"`)

The app shows a username and password box. It sends what's typed to `url` the way the site's
own login form would. The password goes only to the site, over https, and is never saved; the
site's cookies and/or token are saved instead.

```json
"login": {
  "type": "form",
  "url": "/login/login",
  "body": "form",
  "prefetch": { "url": "/login/", "fields": { "_xfToken": "input[name=_xfToken]@value" } },
  "fields": { "login": "{username}", "password": "{password}", "remember": "=1" },
  "cookie": "xf_user",
  "error": ".blockMessage--error",
  "loggedOutWhen": "form#login-form",
  "usernameLabel": "Email or username",
  "message": "Use your forum account."
}
```

| Key | What it does |
|---|---|
| `url` ✔ | Where the login is sent (POST). Copy the form's `action`, or find it in the browser dev tools → Network while logging in. |
| `body` | `"form"` (normal web forms, the default) or `"json"` (APIs). |
| `fields` ✔ | The body. `{username}` and `{password}` are replaced; a value starting with `=` is a fixed text. |
| `prefetch` | A page loaded first, to copy hidden values such as a CSRF token into the body. Each entry is name → selector (HTML) or JSON path. Prefetched values can also be used as `{name}`. |
| `token` | JSON path to a token in the login response, e.g. `"data.access_token"`. |
| `headers` | Headers sent with every request once logged in, e.g. `{"Authorization": "Bearer {token}"}`. |
| `cookie` | The cookie the site sets once you're logged in. Without it, the login has failed. |
| `error` | A selector or JSON path that, if present in the login response, means it failed. Its text is shown. |

Cookies the site sets are kept and sent with every request to it, like a browser does.

### The site's own login page (`"type": "web"`)

Some logins need more than a username and password: captchas, two-step codes, or "log in with
Google". For those, `"type": "web"` opens the site's login page inside the app, and the person
logs in there with the remote. The app watches the page and closes it once logged in, keeping the site's cookies.

```json
"login": {
  "type": "web",
  "url": "/login",
  "doneUrl": "^https://example\\.org/(?!login)",
  "cookie": "session_id"
}
```

* `doneUrl` is a regex for the page address after a successful login.
* `cookie` is the cookie that proves it.
* Give either one, or both (then both must match).
* Make sure `doneUrl` doesn't also match the login page itself.

### For both types

| Key | What it does |
|---|---|
| `loggedOutWhen` | A selector or JSON path that, if found in a feed's response, means the login has expired (e.g. the site shows its login form instead). The app asks to log in again. A 401 or 403 from the site does the same. |
| `optional` | `true`: the site works without an account. The login is offered in the menu but not asked for. Default `false`. |
| `usernameLabel`, `passwordLabel`, `message` | Text for the login screen. |

## 17. robots.txt, pacing, retries and hosts

* **robots.txt** is obeyed unless the file says `"robots": false`. When obeyed, pages the site disallows are refused with a message, and a `Crawl-delay` longer than `minIntervalMs` is honoured.
  * robots.txt is written for search-engine crawlers. If it's your site and it's only there to keep Google out, either set `"robots": false` or let this app in with your robots.txt:

    ```text
    User-agent: surfwhack
    Allow: /

    User-agent: *
    Disallow: /
    ```

* **Pacing.** At most one request per `minIntervalMs` to each host, always. Hosts are paced separately, so a CDN doesn't slow down the site.
* **Retries.** "Too many requests" (429) and "busy" (503) are retried twice, waiting as the site's `Retry-After` asks (up to 30 s) or 2 s, then 4 s. Network errors are retried the same way.
* **Hosts.** Requests can go to any web host, so a site spread over several domains or a CDN works.
* Prefer an official API (`"type": "json"`) to scraping pages. Only use sites you're allowed to read this way.

Extensions that point at sites hosting leaked, stolen or non-consensual material won't be accepted into this folder.

## 18. Testing your file

1. Check it's valid JSON: `python3 -m json.tool extensions/mysite.json`.
2. Try each URL in a browser with the placeholders filled in. Check the items path or selector against what comes back. For HTML, use the browser console: `document.querySelectorAll("li.thread")`.
3. Push the file to `main`, then in the app open **Menu → 🧩 Extensions**. A ⚠ entry tells you what's wrong.
4. Install it and try Explore, a group, a creator, search and Browse.
5. Changed something? Raise `"version"`, push, and use **Update** in the app.

## 19. Full HTML example

A made-up forum, to show every HTML feature together:

```json
{
  "schema": 1,
  "id": "PHOTOFORUM",
  "name": "Photo Forum",
  "prefix": "pf:",
  "version": 1,
  "type": "html",
  "baseUrl": "https://forum.example.org",
  "minIntervalMs": 2000,
  "locked": true,
  "groupNoun": "forum",
  "creatorNoun": "thread",

  "feeds": {
    "explore": {
      "url": "/latest-media?page={page}",
      "paging": { "type": "page", "maxPages": 10 },
      "items": "div.attachment",
      "fields": {
        "id": "@data-attachment-id",
        "image": "a.full@href",
        "video": "video source@src",
        "thumb": "img@src",
        "title": ".caption",
        "creator": { "value": "a.thread@href", "regex": "/threads/([\\w.-]+)" }
      }
    },
    "group": {
      "url": "/forums/{group}/media",
      "paging": { "type": "nextUrl", "next": "a.pageNav-next@href" },
      "items": "div.attachment",
      "fields": { "id": "@data-attachment-id", "image": "a.full@href", "video": "video source@src", "thumb": "img@src" }
    },
    "creator": {
      "url": "/threads/{creator}/",
      "paging": { "type": "nextUrl" },
      "items": "article.message img.bbImage, article.message video",
      "fields": {
        "id": { "value": "@src", "regex": "/attachments/([\\w.-]+)" },
        "image": "@data-url",
        "video": "source@src"
      }
    },
    "search": {
      "url": "/search?q={query}&type=media&page={page}",
      "paging": { "type": "page", "maxPages": 5 },
      "items": "div.attachment",
      "fields": { "id": "@data-attachment-id", "image": "a.full@href", "thumb": "img@src" }
    }
  },

  "groups": {
    "list": {
      "url": "/forums/",
      "items": "div.node--forum",
      "fields": {
        "id": { "value": "a.node-title@href", "regex": "/forums/([\\w.-]+)/" },
        "name": "a.node-title",
        "meta": ".node-description",
        "image": "img.node-icon@src"
      }
    }
  },

  "browse": {
    "threads": {
      "url": "/forums/{group}/",
      "paging": { "type": "nextUrl", "next": "a.pageNav-next@href" },
      "items": "div.structItem--thread",
      "fields": {
        "id": { "value": "a.structItem-title@href", "regex": "/threads/([\\w.-]+)/" },
        "title": ".structItem-title a",
        "image": "img.structItem-cover@src",
        "meta": ".structItem-cell--meta dd"
      }
    }
  }
}
```

In the `creator` feed, pictures and videos both match `items`. There's no `kind`, so a result with a `video` value plays as a video and the rest show as pictures.
