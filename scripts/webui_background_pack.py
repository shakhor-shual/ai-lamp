"""Add the crop control to the background dialog in the vendored NanoBot release."""

from pathlib import Path


def replace(source, old, new):
    if source.count(old) != 1:
        raise ValueError(f"NanoBot background integration marker not found uniquely: {old[:90]}")
    return source.replace(old, new, 1)


def edit(entries, path, replacements):
    source = entries[path].decode()
    for old, new in replacements:
        source = replace(source, old, new)
    entries[path] = source.encode()


def patch_background(entries, dist, manifest):
    settings, = (name for name in entries if name.startswith(dist + "assets/SettingsView-") and name.endswith(".js"))
    preview_css, = (name for name in entries if name.startswith(dist + "assets/SettingsView-") and name.endswith(".css"))
    main_css, = (name for name in entries if name.startswith(dist + "assets/index-") and name.endswith(".css"))

    controls = "ailamp-background-controls.js"
    entries[dist + "assets/" + controls] = Path(__file__).with_name("webui_background_controls.js").read_bytes()
    manifest["./ailamp-background-controls.js"] = {"file": "assets/" + controls}
    entries[settings] = (
        f'import {{cropControls}} from "./{controls}";\n'.encode()
        + entries[settings]
    )

    edit(entries, dist + manifest["index.html"]["file"], (
        ('[f,h]=l.useState(88),[p,m]=l.useState(!1)',
         '[f,h]=l.useState(88),[crop,setCrop]=l.useState("center"),[p,m]=l.useState(!1)'),
        ('(u(O.blur),h(O.veil),S("ready"))',
         '(u(O.blur),h(O.veil),setCrop(["top","bottom"].includes(O.crop)?O.crop:"center"),S("ready"))'),
        ('R.style.setProperty("--custom-background-tint",`${f/100}`),()=>',
         'R.style.setProperty("--custom-background-tint",`${f/100}`),'
         'R.style.setProperty("--ailamp-background-crop",`center ${crop}`),()=>'),
        ('R.style.removeProperty("--custom-background-tint")}},[d,f])',
         'R.style.removeProperty("--custom-background-tint"),R.style.removeProperty("--ailamp-background-crop")}},[d,f,crop])'),
        ('j=async(R,T)=>{m(!0),g(!1);const O=++y.current.style;u(R),h(T);',
         'j=async(R,T,position)=>{m(!0),g(!1);const O=++y.current.style;u(R),h(T),setCrop(position);'),
        ('t.requestMutation("background.style",{blur:R,veil:T})',
         't.requestMutation("background.style",{blur:R,veil:T,crop:position})'),
        ('(u(d),h(f),g(!0))', '(u(d),h(f),setCrop(crop),g(!0))'),
        ('image:a,blur:d,veil:f,setStyle:j', 'image:a,blur:d,veil:f,crop,setStyle:j'),
        ('function yc(e,t){',
         'window.aiLampGetChatTheme=()=>yc(Gf(),matchMedia("(prefers-color-scheme: dark)").matches);'
         'window.aiLampSetChatTheme=theme=>{'
         'if(theme!=="light"&&theme!=="dark")return false;'
         'try{localStorage.setItem(fl,theme);'
         'window.dispatchEvent(new StorageEvent("storage",{key:fl,storageArea:localStorage}));return true}'
         'catch{return false}};'
         'function yc(e,t){'),
        ('const zR=5e3,y1="nanobot:notification-status"',
         'window.aiLampMigrateChatZoom=percent=>{'
         'const preferences=br();if(preferences.readingTextSize!=="standard")return true;'
         'const size=Math.min(VR,Math.max(FR,Math.round(16*percent/100)));'
         'if(percent===100)return true;'
         'UR({...preferences,readingTextSize:"custom",customReadingTextSize:size});'
         'return br().readingTextSize==="custom"&&br().customReadingTextSize===size};'
         'const zR=5e3,y1="nanobot:notification-status"'),
    ))
    edit(entries, settings, (
        ('[y,N]=o.useState(88),P=m?',
         '[y,N]=o.useState(88),[crop,setCrop]=o.useState("center"),P=m?'),
        ('const A=!!u||s.hasBackground&&!m,k=b!==s.blur||y!==s.veil,E=!!u||m&&s.hasBackground||k,'
         'S=j=>{s.busy||(d(j),l(null),p(!1),f(!1),g(!1),x(s.blur),N(s.veil),s.clearError())},D=async()=>',
         'const A=!!u||s.hasBackground&&!m,k=b!==s.blur||y!==s.veil||crop!==s.crop,E=!!u||m&&s.hasBackground||k,'
         'S=j=>{s.busy||(d(j),l(null),p(!1),f(!1),g(!1),x(s.blur),N(s.veil),setCrop(s.crop),s.clearError())},D=async()=>'),
        ('await s.setStyle(b,y)', 'await s.setStyle(b,y,crop)'),
        ('"--custom-background-tint":`${y/100}`},children:A?',
         '"--custom-background-tint":`${y/100}`,backgroundPosition:`center ${crop}`},children:A?'),
        ('s.loadError&&e.jsxs("div",{role:"alert",className:"flex items-center gap-2 text-xs text-destructive"',
         'A&&cropControls(e,crop,setCrop,s.busy),'
         's.loadError&&e.jsxs("div",{role:"alert",className:"flex items-center gap-2 text-xs text-destructive"'),
    ))
    edit(entries, main_css, (
        ('background:var(--custom-background-image) center / cover fixed no-repeat',
         'background:var(--custom-background-image) var(--ailamp-background-crop,center center) / cover fixed no-repeat'),
    ))
    edit(entries, preview_css, (
        ('background:var(--custom-background-image) center / cover;',
         'background:var(--custom-background-image) var(--ailamp-background-crop,center center) / cover;'),
    ))
    entries[preview_css] += b"""
.background-settings-dialog{grid-template-columns:minmax(0,1fr)}
.background-settings-footer{flex-wrap:wrap}
.ailamp-background-crop{display:flex;align-items:center;gap:6px;flex-wrap:wrap}
.ailamp-background-crop span{margin-inline-end:auto}
.ailamp-background-crop button{display:grid;place-items:center;min-width:44px;min-height:44px;border:1px solid hsl(var(--border));border-radius:8px;color:hsl(var(--foreground))}
.ailamp-background-crop button[aria-pressed=true]{border-color:hsl(var(--ring));background:hsl(var(--accent))}
.ailamp-background-crop button:focus-visible{outline:2px solid hsl(var(--ring));outline-offset:2px}
@media(orientation:portrait){.background-settings-preview{width:auto;height:min(35dvh,320px);min-height:0;aspect-ratio:9/16;justify-self:center}}
"""
    patch_style_storage(entries)
    return b"".join(entries[path] for path in (settings, preview_css, main_css, dist + "assets/" + controls))


def patch_style_storage(entries):
    edit(entries, "nanobot/webui/background.py", (
        ('def load_background_style(directory: Path) -> dict[str, int]:',
         'CROP_POSITIONS = ("top", "center", "bottom")\n\n\n'
         'def load_background_style(directory: Path) -> dict[str, int | str]:'),
        ('default = {"blur": 5, "veil": 88}', 'default = {"blur": 5, "veil": 88, "crop": "center"}'),
        ('    blur, veil = style.get("blur"), style.get("veil")',
         '    blur, veil = style.get("blur"), style.get("veil")\n    crop = style.get("crop")'),
        ('        "veil": veil if _valid_veil(veil) else default["veil"],',
         '        "veil": veil if _valid_veil(veil) else default["veil"],\n'
         '        "crop": crop if isinstance(crop, str) and crop in CROP_POSITIONS else default["crop"],'),
        ('def save_background_style(directory: Path, blur: object, veil: object) -> None:',
         'def save_background_style(directory: Path, blur: object, veil: object, crop: object = None) -> None:'),
        ('    data = json.dumps({"blur": blur, "veil": veil},',
         '    if crop is None:\n'
         '        crop = load_background_style(directory)["crop"]\n'
         '    if not isinstance(crop, str) or crop not in CROP_POSITIONS:\n'
         '        raise ValueError("Invalid background crop")\n'
         '    data = json.dumps({"blur": blur, "veil": veil, "crop": crop},'),
    ))
    edit(entries, "nanobot/webui/inbound_commands.py", (
        ('await asyncio.to_thread(save_background_style, directory, payload.get("blur"), payload.get("veil"))',
         'await asyncio.to_thread(\n'
         '                                            save_background_style, directory,\n'
         '                                            payload.get("blur"), payload.get("veil"), payload.get("crop"),\n'
         '                                        )'),
    ))
