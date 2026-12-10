listOf("en").map { lang ->
    Extension(
        name = "Chikari",
        versionCode = 1,
        libVersion = "2",
        lang = lang,
        description = "Search, browse, and read English novels from Chikari",
        nsfw = true,
        enableJs = false,
        icon = DEFAULT_ICON,
    )
}.also(::register)
