package dev.toolkit.client;

import net.minecraft.network.chat.Component;

/**
 * The one place UI text is resolved. Every user-visible string in the editor,
 * the rules screen, the prediction screen, the snapshot tab and the automation
 * tab is a translation key in {@code assets/toolkit/lang/en_us.json} (source of
 * truth) with a complete {@code zh_cn.json}.
 *
 * <p>{@link #s(String, Object...)} is for the places that need a plain
 * {@code String} (status fields, row labels drawn with {@code graphics.text});
 * {@link #c(String, Object...)} builds a widget {@link Component}. Both support
 * positional arguments, e.g. {@code toolkit.status.hits} with {@code %s}.
 *
 * <p>No English copy may be passed to either method: the key set is enforced by
 * {@code dev.toolkit.core.i18n.I18nSelfTest}.
 */
public final class I18n {

    private I18n() {}

    /** A translatable widget label. */
    public static Component c(String key, Object... args) {
        return Component.translatable(key, args);
    }

    /** The resolved text for a key, in the player's selected language. */
    public static String s(String key, Object... args) {
        return Component.translatable(key, args).getString();
    }
}
