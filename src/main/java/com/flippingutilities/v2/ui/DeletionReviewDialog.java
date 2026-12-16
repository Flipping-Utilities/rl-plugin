package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.model.DeletionReview;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import javax.swing.BorderFactory;
import javax.swing.BoxLayout;
import javax.swing.JCheckBox;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;

/**
 * The list of trades removed from an account's 1.x file outside 2.0 (review m3). Nothing is ticked: keeping them is
 * the default. The user ticks the ones to delete and sees the profit of the transactions they count in before
 * confirming.
 */
final class DeletionReviewDialog
{
	private DeletionReviewDialog()
	{
	}

	/** The trades to delete (empty: keep them all), or null when cancelled. EDT. */
	static Set<String> ask(Component parent, DeletionReview review)
	{
		JPanel list = new JPanel();
		list.setLayout(new BoxLayout(list, BoxLayout.Y_AXIS));
		Map<String, JCheckBox> boxes = new LinkedHashMap<>();
		JLabel total = new JLabel();
		Runnable update = () ->
		{
			Set<String> ids = ticked(boxes);
			total.setText(ids.isEmpty() ? "Nothing ticked: every trade is kept and written back into the 1.x file."
				: "Deleting " + UiFormat.plural(ids.size(), "trade", "trades") + " takes away transactions worth "
				+ UiFormat.signedGp(review.profit(ids)) + " of profit (what's left is matched again). A backup is saved first.");
		};
		ZoneId zone = ZoneId.systemDefault();
		for (DeletionReview.Row r : review.getRows())
		{
			long unit = r.getQty() == 0 ? 0 : r.getSpent() / r.getQty();
			String txs = r.getTransactions().isEmpty() ? "not in any transaction"
				: "in " + UiFormat.plural(r.getTransactions().size(), "transaction", "transactions")
				+ ", " + UiFormat.signedGp(review.profit(java.util.Collections.singleton(r.getTradeId()))) + " profit";
			JCheckBox box = new JCheckBox("<html>" + escape(r.getItemName()) + " &middot; " + (r.isBuy() ? "bought " : "sold ")
				+ UiFormat.qty(r.getQty()) + " at " + UiFormat.price(unit) + " &middot; " + UiFormat.shortDay(r.getAt(), zone)
				+ "<br><small>" + txs + "</small></html>");
			box.addActionListener(e -> update.run());
			boxes.put(r.getTradeId(), box);
			list.add(box);
		}
		update.run();
		JScrollPane scroll = new JScrollPane(list);
		scroll.setPreferredSize(new Dimension(420, Math.min(360, 48 * review.getRows().size() + 16)));
		JPanel body = new JPanel(new BorderLayout(0, 8));
		body.add(new JLabel("<html><div style='width:400px'>" + UiFormat.plural(review.getRows().size(), "trade was", "trades were")
			+ " removed from " + escape(review.getDisplayName()) + "'s 1.x file outside"
			+ " 2.0 (1.x, an older copy of the file, or a second client). Usually that's a stale copy and they should be kept."
			+ " Tick the ones you really deleted.</div></html>"), BorderLayout.NORTH);
		body.add(scroll, BorderLayout.CENTER);
		total.setBorder(BorderFactory.createEmptyBorder(4, 0, 0, 0));
		body.add(total, BorderLayout.SOUTH);
		Object[] options = {"Apply", "Cancel"};
		int choice = JOptionPane.showOptionDialog(parent, body, "Trades removed outside 2.0", JOptionPane.DEFAULT_OPTION,
			JOptionPane.PLAIN_MESSAGE, null, options, options[1]);
		return choice == 0 ? ticked(boxes) : null;
	}

	private static Set<String> ticked(Map<String, JCheckBox> boxes)
	{
		Set<String> out = new LinkedHashSet<>();
		boxes.forEach((id, b) ->
		{
			if (b.isSelected())
			{
				out.add(id);
			}
		});
		return out;
	}

	private static String escape(String s)
	{
		return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
	}
}
