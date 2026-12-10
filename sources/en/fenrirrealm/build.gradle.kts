listOf("en").map { lang ->
    Extension(
        name = "FenrirRealm",
        versionCode = 1,
        libVersion = "2",
        lang = lang,
        description = "Browse and read English novels from Fenrir Realm",
        nsfw = true,
        enableJs = false,
        icon = DEFAULT_ICON,
    )
}.also(::register)
