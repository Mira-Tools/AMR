# Exchange form of presets and mods (AMR and Mira)

Version 1. Implemented in AMR: `library/PresetModels.kt` (`PresetExchange`), `library/PackModels.kt`, `library/ModPacks.kt`.
Everything is UTF-8. Readers ignore fields they do not know and refuse a higher `version` only when they cannot make sense of it.

## 1. Part keys

A part is `<bundle>|<kind>:<subject>`; a file that has no parts is `<bundle>|*`.

- `<bundle>`: the game's logical path in lower case, without the content mark (`avg_4178_alanna_1.ab`, not `….fb6d92.ab`).
- The Android and the Windows client use the same logical paths and the same prefab names, so a key means the same on both.

| Exchange (as AMR names it) | Mira (`resource_groups.rs`) |
|---|---|
| `chararts/char_002_amiya.ab\|art:char_002_amiya_2` | `chararts/char_002_amiya.ab::illustration::char_002_amiya_2` |
| `skinpack/char_002_amiya.ab\|battle:char_002_amiya_epoque#4` | `…::battle::char_002_amiya_epoque#4` |
| `…\|base:<outfit>` | `…::base::<outfit>` |
| `arts/dynchars/<x>.ab\|dynamic:<x>` | `arts/dynchars/<x>.ab::dynamic::<x>` |
| `avg/imgs/<album>.ab\|cg:<picture>` | `avg/imgs/<album>.ab::picture::<picture>` |
| `avg/images/<x>.ab\|cg:<x>`, `avg/backgrounds/<x>.ab\|cg:<x>` | the bundle's path alone (a picture with a bundle of its own) |
| `avg/characters/<x>.ab\|story:<x>` | the bundle's path alone |
| `<bundle>\|*` | the bundle's path alone |

Stages of the default look are `_1`, `_1+`, `_2` in both. A Mira key of the older kind without a stage stands for all three: write one token each.
When reading, Mira turns `cg`/`story` of a bundle that is not an album (`^avg/(imgs|bg)/`) and `*` into the plain path.

## 2. A preset

```json
{
  "format": "arknights-preset",
  "version": 1,
  "app": "AMR 1.3.0",
  "time": "2027-01-01T08:00:00Z",
  "presets": [
    {
      "name": "夏日",
      "note": "",
      "only": true,
      "items": [
        {
          "parts": ["chararts/char_002_amiya.ab|art:char_002_amiya_2"],
          "name": "制冰机合集", "author": "制冰机", "link": "https://…",
          "file": "<sha1>", "source": "<sha1>"
        },
        { "parts": ["chararts/char_002_amiya.ab|battle:char_002_amiya"], "original": true }
      ]
    }
  ]
}
```

- `only` (default `false`): using the preset changes the listed parts and nothing else. `false`: every part that is not listed goes back to the game's own.
- An item is one version. `parts` has several entries when the version is tied to several parts and switches them together.
- `original: true`: these parts have the game's own. It has no other fields. Useful with `only`.
- `name`, `author`, `link`: for the person who does not have the version. `link` is `http(s)` only; anything else is dropped.
- No ids, folders or file names of the sender's library.

### Finding a version

`source` is the SHA-1 of the bundle as it was imported, byte for byte, before anything was cut or converted. It is the identity both apps share.
`file` is the SHA-1 of what AMR keeps: the part cut out of that bundle, or the bundle itself. Mira need not write it.

Order in AMR (`PresetLookup.find`): same `file` and a common part; same `source` and a common part. Of several matches the one in use wins.

For Mira:
- write `source` from the untouched `.ab`: `conversion.original` in the store points to it under `OriginalBundles`; a version that still holds its bundle is that bundle. Take SHA-1 once and remember it beside `conversion` (the store has SHA-256 of the folder there, which is not the same thing).
- a version made of loose pictures has no `source`. Leave both hashes out. The receiver then sees it as missing, with its name; a match by name and part alone should be offered, not assumed.
- `PresetMod.character_name`/`mod_name` stay Mira's own. When importing, resolve every item to a version once and save Mira's names; keep unresolved items in the preset (`other`) so they can be found after the Mod is added.

### As text

`AKP1.` + base64url without padding of the raw deflate (no zlib header) of the JSON above, on one line. Readers look for `AKP1\.[A-Za-z0-9_-]{8,}` anywhere in the text, so words around it do no harm. AMR shares it with a line that says the preset's name and size.

Limits a reader applies: 4 MB of JSON, 50 presets, 5000 items each, names of 60 (preset) and 120 (version) characters, a part key as in section 1 without `\ : * ? " < > |` in the path.

### Import in both apps

The presets are added beside the existing ones under new ids; a taken name gets a number. Nothing is switched by an import. The list shows which versions are there and which are missing.

## 3. An archive of mods

A ZIP. Bundles and pictures are stored without compressing them again. The first entry is `pack.json`, which is how AMR knows its own archives without unpacking them.

```
pack.json
presets.json            optional, the form of section 2
mods/01/version.json    AMR's own record
mods/01/<name>.ab
mods/01/previews/image0.webp
mods/02/…
```

`pack.json`:

```json
{
  "format": "arknights-mods", "version": 1, "app": "AMR 1.3.0", "time": "…",
  "mods": [
    {
      "folder": "mods/01", "name": "制冰机合集", "author": "制冰机", "note": "", "tags": ["夏日"], "link": "",
      "bundle": "chararts/char_002_amiya.ab", "parts": ["art:char_002_amiya_2"],
      "file": "char_002_amiya.ab", "size": 2033664, "sha1": "…", "cut": true, "source": "…", "previews": ["image0.webp"]
    }
  ]
}
```

- `parts` are the keys of section 1 without the bundle. `sha1` is that of the file in the archive; `source` as above.
- `cut`: the bundle holds these parts and nothing else. It is still a complete bundle with the game's `m_AssetBundleName`, so any manager that imports bundles can import the archive as it is; `pack.json` only adds names, notes and pictures.
- For the exchange with Mira the useful hash after an import is `source`, not the hash of the cut file: keep it (`conversion.sourceSha1`) so that presets match later.
- Passwords of the archives a mod came from are never written.

AMR restores an archive directly when every folder has a `version.json`. An archive written by another program goes through the normal import (leave `pack.json` out, or do not make it the first entry): that measures the bundles against the game, which a foreign record cannot do.

What a reader must not trust: folder and file names (AMR makes its own from the game path), ids (a taken one is replaced), checksums (taken again; a mismatch refuses the version).

## 4. A backup of the library

A folder the user picks: one archive as in section 3 for each version, named `<name> [<id>].zip`, and `AMR-library.json` with the current records, presets, rotations and what was in use. A later backup into the same folder writes only new versions and the index. What the folder holds and the library no longer has stays in the index, so a second phone or an emptied library takes nothing away. The index is written as `AMR-library.new.json` first; a reader takes that one when the other is damaged. Restoring adds what the library does not have; what was in use at the time becomes a preset, the game is not touched.
