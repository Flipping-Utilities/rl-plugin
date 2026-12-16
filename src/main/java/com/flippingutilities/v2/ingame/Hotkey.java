package com.flippingutilities.v2.ingame;

import lombok.Value;

import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;

/**
 * A hotkey matched by key code + modifiers, independent of {@code KeyEvent.getKeyText} (localized, and the cause of
 * 1.x hotkeys not working on AZERTY/QWERTZ and non-Latin layouts).
 * <p>
 * The key code is the <em>extended</em> key code: for keys that produce a character it is derived from that
 * character on the user's layout (so the key labelled "é" on AZERTY binds as é), for other keys it is the VK code.
 */
@Value
public class Hotkey
{
	public static final int MODIFIER_MASK = InputEvent.SHIFT_DOWN_MASK | InputEvent.CTRL_DOWN_MASK
		| InputEvent.ALT_DOWN_MASK | InputEvent.META_DOWN_MASK;

	int keyCode;
	int modifiers;

	/** The hotkey of a key press, or null for a lone modifier key / undefined key. */
	public static Hotkey of(KeyEvent e)
	{
		int code = codeOf(e);
		if (code == KeyEvent.VK_UNDEFINED || isModifierKey(code))
		{
			return null;
		}
		return new Hotkey(code, e.getModifiersEx() & MODIFIER_MASK);
	}

	/** True when the key press is this hotkey (same key, same modifiers). */
	public boolean matches(KeyEvent e)
	{
		if ((e.getModifiersEx() & MODIFIER_MASK) != modifiers)
		{
			return false;
		}
		return keyCode == codeOf(e) || keyCode == e.getKeyCode();
	}

	/**
	 * The 1.x key string ("p", "o", "1"...): its character's extended key code, no modifiers. Null for an empty or
	 * multi-character key (1.x only ever matched what {@code getKeyText(...).toLowerCase()} returned, which for
	 * letters and digits is the character itself).
	 */
	public static Hotkey fromLegacyKey(String key)
	{
		if (key == null || key.length() != 1)
		{
			return null;
		}
		int code = KeyEvent.getExtendedKeyCodeForChar(Character.toUpperCase(key.charAt(0)));
		if (code == KeyEvent.VK_UNDEFINED)
		{
			code = KeyEvent.getExtendedKeyCodeForChar(key.charAt(0));
		}
		return code == KeyEvent.VK_UNDEFINED ? null : new Hotkey(code, 0);
	}

	/** The 1.x key string for this hotkey when 1.x could match it (a plain letter/digit), else "". */
	public String legacyKey()
	{
		if (modifiers != 0)
		{
			return "";
		}
		if ((keyCode >= KeyEvent.VK_A && keyCode <= KeyEvent.VK_Z) || (keyCode >= KeyEvent.VK_0 && keyCode <= KeyEvent.VK_9))
		{
			return String.valueOf((char) Character.toLowerCase(keyCode));
		}
		return "";
	}

	/** Short label for chips and the editor: "O", "Ctrl+O", "F2", "é". */
	public String label()
	{
		StringBuilder sb = new StringBuilder();
		if ((modifiers & InputEvent.CTRL_DOWN_MASK) != 0)
		{
			sb.append("Ctrl+");
		}
		if ((modifiers & InputEvent.ALT_DOWN_MASK) != 0)
		{
			sb.append("Alt+");
		}
		if ((modifiers & InputEvent.SHIFT_DOWN_MASK) != 0)
		{
			sb.append("Shift+");
		}
		if ((modifiers & InputEvent.META_DOWN_MASK) != 0)
		{
			sb.append("Meta+");
		}
		sb.append(keyName(keyCode));
		return sb.toString();
	}

	static String keyName(int code)
	{
		if ((code >= KeyEvent.VK_A && code <= KeyEvent.VK_Z) || (code >= KeyEvent.VK_0 && code <= KeyEvent.VK_9))
		{
			return String.valueOf((char) code);
		}
		if ((code & 0x01000000) != 0)
		{
			// extended key code of a character: the character itself
			return new String(Character.toChars(code ^ 0x01000000)).toUpperCase();
		}
		String text = KeyEvent.getKeyText(code);
		return text == null || text.isEmpty() ? "#" + code : text;
	}

	private static int codeOf(KeyEvent e)
	{
		int ext = e.getExtendedKeyCode();
		return ext != KeyEvent.VK_UNDEFINED ? ext : e.getKeyCode();
	}

	private static boolean isModifierKey(int code)
	{
		return code == KeyEvent.VK_SHIFT || code == KeyEvent.VK_CONTROL || code == KeyEvent.VK_ALT
			|| code == KeyEvent.VK_META || code == KeyEvent.VK_ALT_GRAPH || code == KeyEvent.VK_WINDOWS;
	}

	@Override
	public String toString()
	{
		return label();
	}
}
