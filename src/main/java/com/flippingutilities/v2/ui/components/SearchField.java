package com.flippingutilities.v2.ui.components;

import java.awt.BorderLayout;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import javax.swing.BorderFactory;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JTextField;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;

/**
 * "Search any item…": a flat text field with a painted magnifier, placeholder and a clear cross. Fires
 * {@code onChange} on every edit, {@code onEnter} on Enter, {@code onMove} on up (-1) and down (1); Escape clears.
 */
public class SearchField extends JPanel
{
	/** Longest first; the empty field shows the first that fits. */
	private final String[] hints;
	private final JTextField field = new JTextField()
	{
		@Override
		protected void paintComponent(Graphics g0)
		{
			super.paintComponent(g0);
			if (getText().isEmpty())
			{
				Graphics2D g = (Graphics2D) g0.create();
				try
				{
					Theme.hints(g);
					g.setFont(getFont());
					g.setColor(Theme.DIM);
					int y = (getHeight() + g.getFontMetrics().getAscent() - g.getFontMetrics().getDescent()) / 2;
					g.drawString(hint(g.getFontMetrics()), getInsets().left, y);
				}
				finally
				{
					g.dispose();
				}
			}
		}
	};
	private final JLabel clear = new JLabel(Glyph.CROSS.icon(10, Theme.LIGHT));
	private Consumer<String> onChange = s -> { };
	private Runnable onEnter = () -> { };
	private IntConsumer onMove = by -> { };
	private boolean muted;

	/** @param hints the placeholder, then shorter forms of it for a narrow field */
	public SearchField(String... hints)
	{
		super(new BorderLayout(4, 0));
		this.hints = hints;
		setBackground(Theme.CARD);
		setBorder(BorderFactory.createEmptyBorder(0, 6, 0, 6));
		JLabel glass = new JLabel(Glyph.SEARCH.icon(12, Theme.LIGHT));
		add(glass, BorderLayout.WEST);
		field.setFont(Theme.small());
		field.setForeground(Theme.TEXT);
		field.setCaretColor(Theme.TEXT);
		field.setBackground(Theme.CARD);
		field.setOpaque(false);
		field.setBorder(BorderFactory.createEmptyBorder());
		add(field, BorderLayout.CENTER);
		clear.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
		clear.setToolTipText("Clear");
		clear.setVisible(false);
		clear.addMouseListener(new MouseAdapter()
		{
			@Override
			public void mouseReleased(MouseEvent e)
			{
				setText("");
			}
		});
		// easier to hit than the cross alone
		clear.setPreferredSize(new Dimension(18, 0));
		add(clear, BorderLayout.EAST);
		field.getDocument().addDocumentListener(new DocumentListener()
		{
			@Override
			public void insertUpdate(DocumentEvent e)
			{
				changed();
			}

			@Override
			public void removeUpdate(DocumentEvent e)
			{
				changed();
			}

			@Override
			public void changedUpdate(DocumentEvent e)
			{
				changed();
			}
		});
		field.addKeyListener(new KeyAdapter()
		{
			@Override
			public void keyPressed(KeyEvent e)
			{
				if (e.getKeyCode() == KeyEvent.VK_ENTER)
				{
					onEnter.run();
				}
				else if (e.getKeyCode() == KeyEvent.VK_UP || e.getKeyCode() == KeyEvent.VK_DOWN)
				{
					onMove.accept(e.getKeyCode() == KeyEvent.VK_UP ? -1 : 1);
					e.consume();
				}
				else if (e.getKeyCode() == KeyEvent.VK_ESCAPE && !field.getText().isEmpty())
				{
					setText("");
					e.consume();
				}
			}
		});
		field.getAccessibleContext().setAccessibleName(hints[0]);
	}

	private String hint(FontMetrics fm)
	{
		for (String s : hints)
		{
			if (fm.stringWidth(s) <= field.getWidth())
			{
				return s;
			}
		}
		return hints[hints.length - 1];
	}

	private void changed()
	{
		clear.setVisible(!field.getText().isEmpty());
		if (!muted)
		{
			onChange.accept(field.getText());
		}
	}

	public SearchField onChange(Consumer<String> onChange)
	{
		this.onChange = onChange;
		return this;
	}

	public SearchField onEnter(Runnable onEnter)
	{
		this.onEnter = onEnter;
		return this;
	}

	public SearchField onMove(IntConsumer onMove)
	{
		this.onMove = onMove;
		return this;
	}

	public String getText()
	{
		return field.getText();
	}

	/** Sets the text and fires onChange. */
	public void setText(String text)
	{
		field.setText(text);
	}

	/** Sets the text without firing onChange (e.g. after opening a hit). */
	public void setTextQuietly(String text)
	{
		muted = true;
		try
		{
			field.setText(text);
		}
		finally
		{
			muted = false;
		}
	}

	public JTextField field()
	{
		return field;
	}

	@Override
	public Dimension getPreferredSize()
	{
		return new Dimension(super.getPreferredSize().width, 24);
	}

	@Override
	public Dimension getMaximumSize()
	{
		return new Dimension(Integer.MAX_VALUE, 24);
	}
}
