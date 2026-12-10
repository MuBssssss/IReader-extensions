listOf("en").map { lang ->
    Extension(
        name = "WeTriedTLS",
        versionCode = 1,
        libVersion = "2",
        lang = lang,
        description = "Browse and read English novels from We Tried TLS",
        nsfw = true,
        enableJs = false,
        icon = DEFAULT_ICON,
    )
}.also(::register)
