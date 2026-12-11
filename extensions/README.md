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
8. [Groups (categories, boards, tags…)](#8-groups)
9. [Browse: forums and threads](#9-browse-forums-and-threads)
10. [Logging in](#10-logging-in)
11. [robots.txt, pacing and hosts](#11-robotstxt-pacing-and-hosts)
12. [Testing your file](#12-testing-your-file)
13. [Full HTML example](#13-full-html-example)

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
| `schema` | – | Always `1` for now. A file that asks for a newer schema is shown as "needs a newer version of the app". |
| `id` | ✔ | 2–31 CAPITALS, digits or `_`, starting with a letter, e.g. `"NASA"`. It must never change: saved favourites use it. |
| `name` | ✔ | The name shown in the app. |
| `prefix` | – | 1–6 lower-case letters or digits followed by `:`, e.g. `"nasa:"`. Added to every item id so items from different sources never clash. Don't change it after release. Default: made from `id`. |
| `version` | – | A whole number. Raise it on every change. Default `1`. |
| `description` | – | Shown before installing. |
| `type` | – | `"json"` (an API) or `"html"` (web pages). Default `"json"`. |
| `baseUrl` | ✔ | `https://…`. Relative request URLs are resolved against it. |
| `hosts` | – | No longer needed: requests may go to any web host (e.g. a CDN serving the API's JSON). Kept for older files. |
| `robots` | – | `false` ignores the site's robots.txt. Use it for your own site when robots.txt is only there to keep search engines out. Default `true`. See [section 11](#11-robotstxt-pacing-and-hosts). |
| `login` | – | Lets people log in to the site. See [section 10](#10-logging-in). |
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
  Placeholders are URL-encoded. They are `{page}`, `{cursor}`, `{group}`, `{creator}`, `{query}` and `{sort}`.
* `items` finds the list of results. For JSON it's a [path](#5-reading-json-type-json). For HTML it's a CSS selector matching one element per result.
* `fields` maps each result to what the app needs; see the next section.
* `paging` is described in [section 7](#7-paging).

## 4. Fields

Media feeds need `id` and at least one of `video` or `image`.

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

* **an expression**: a JSON path (`"data.0.title"`) or an HTML selector (`"h2 a@href"`);
* **a template** containing `{…}`, where each `{expression|filter|filter}` is replaced:
  `"https://cdn.example.com/{id}/{file|url}.mp4"`
  * Filters: `url` (URL-encode), `lower`, `upper`, `trim`.
  * If any expression in the template is missing, the field is missing.
* **a literal**, starting with `=`: `"kind": "=video"`;
* **an object with a regex**: `{"value": "<one of the above>", "regex": "…"}`. The regex's first group is kept (or the whole match if there's no group), and no match means the field is missing:

  ```json
  "id": { "value": "a.thread@href", "regex": "/thread/(\\d+)" }
  ```

  Remember JSON needs `\\` for each regex backslash.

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

Only server-rendered HTML can be read: the app doesn't run JavaScript. If the content is missing from **View source** in a browser, look for the site's JSON API instead (browser dev tools → Network).

Pages must be `text/html`, at most 5 MB. Redirects are followed (up to 5), and every hop is checked against robots.txt (unless `"robots": false`).

## 7. Paging

| `paging` | How the next page is found |
|---|---|
| none, or `{"type": "none"}` | a single page |
| `{"type": "page", "start": 1, "maxPages": 100}` | `{page}` counts up from `start` until a page has no results or `maxPages` is reached |
| `{"type": "cursor", "next": "meta.next_cursor"}` | JSON: `{cursor}` is `""` at first, then the value at that path in the last response; stops when it's missing or empty |
| `{"type": "nextUrl", "next": "links.next"}` | JSON: the next page's full URL is at that path |
| `{"type": "nextUrl", "next": "a.next@href"}` | HTML: the next link found by that selector. Leave `next` out to auto-detect `rel="next"`, `.next` or a link saying "Next" / "›" / "»" |

## 8. Groups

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

## 9. Browse: forums and threads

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

## 10. Logging in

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

## 11. robots.txt, pacing and hosts

* **robots.txt** is obeyed unless the file says `"robots": false`. When obeyed, pages the site disallows are refused with a message, and a `Crawl-delay` longer than `minIntervalMs` is honoured.
  * robots.txt is written for search-engine crawlers. If it's your site and it's only there to keep Google out, either set `"robots": false` or let this app in with your robots.txt:

    ```text
    User-agent: surfwhack
    Allow: /

    User-agent: *
    Disallow: /
    ```

* **Pacing.** At most one request per `minIntervalMs` to the site, always.
* **Hosts.** Requests can go to any web host, so a site spread over several domains or a CDN works.
* Prefer an official API (`"type": "json"`) to scraping pages. Only use sites you're allowed to read this way.

Extensions that point at sites hosting leaked, stolen or non-consensual material won't be accepted into this folder.

## 12. Testing your file

1. Check it's valid JSON: `python3 -m json.tool extensions/mysite.json`.
2. Try each URL in a browser with the placeholders filled in. Check the items path or selector against what comes back. For HTML, use the browser console: `document.querySelectorAll("li.thread")`.
3. Push the file to `main`, then in the app open **Menu → 🧩 Extensions**. A ⚠ entry tells you what's wrong.
4. Install it and try Explore, a group, a creator, search and Browse.
5. Changed something? Raise `"version"`, push, and use **Update** in the app.

## 13. Full HTML example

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
