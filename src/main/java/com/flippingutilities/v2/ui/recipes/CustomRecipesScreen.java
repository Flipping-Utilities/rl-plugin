package com.flippingutilities.v2.ui.recipes;

import com.flippingutilities.itemview.ItemRef;
import com.flippingutilities.v2.recipes.RecipeEditor;
import com.flippingutilities.v2.ui.Nav;
import com.flippingutilities.v2.ui.Screen;
import com.flippingutilities.v2.ui.SidebarController;
import com.flippingutilities.v2.ui.components.BackHeader;
import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.SearchField;
import com.flippingutilities.v2.ui.components.SectionHeader;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Txt;
import com.flippingutilities.v2.ui.components.Ui;
import com.flippingutilities.v2.ui.components.WrapText;
import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.RecipeEditorSource;
import com.flippingutilities.v2.ui.model.RecipeEditorSource.RecipeDraft;
import java.awt.BorderLayout;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import javax.swing.JCheckBox;
import javax.swing.JTextField;
import javax.swing.border.EmptyBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;

/**
 * About › "Custom recipes…": the user's own recipes (2.0's port of the 1.x recipe editor), listed with Edit and
 * Remove, and an editor in place: a name, inputs and outputs with amounts (whole, decimal or a fraction), and an item
 * search to add components. Saved through {@code RecipeService} (both the 2.0 list and the 1.x mirror).
 */
public class CustomRecipesScreen extends Screen
{
	private static final int RESULTS = 6;

	private final BackHeader header;
	private final Stack list = new Stack(Theme.GAP);
	private final Stack editor = new Stack(Theme.GAP);
	private final WrapText none = WrapText.small("No custom recipes yet. The catalog's recipes are matched already; add "
		+ "your own for what it lacks.", Theme.DIM);
	private final FlatButton add = FlatButton.outline("New recipe", () -> openEditor(new RecipeDraft(null, "",
		Collections.emptyList(), Collections.emptyList(), false)));
	private List<RecipeDraft> shown = Collections.emptyList();
	private boolean bound;
	/** The recipe being edited, or null in the list. Changed on the EDT only. */
	private RecipeDraft editing;

	public CustomRecipesScreen(SidebarController ctl, Nav nav)
	{
		super(ctl, nav);
		header = new BackHeader("Custom recipes", this::back);
		header.setBorder(new EmptyBorder(4, Theme.PAD, 0, Theme.PAD));
		add(header, BorderLayout.NORTH);
		body.add(list);
		body.add(none);
		body.add(add);
		body.add(editor);
		editor.setVisible(false);
	}

	private RecipeEditorSource source()
	{
		return ctl.sources().getRecipes();
	}

	private void back()
	{
		if (editing != null)
		{
			closeEditor();
			return;
		}
		nav.back();
	}

	@Override
	public void refresh()
	{
		ctl.load("customRecipes", () -> source().recipes(), this::bind);
	}

	void bind(List<RecipeDraft> recipes)
	{
		if (bound && recipes.equals(shown))
		{
			return;
		}
		bound = true;
		shown = recipes;
		header.setRight(recipes.isEmpty() ? null : String.valueOf(recipes.size()));
		list.removeAll();
		for (RecipeDraft r : recipes)
		{
			list.add(row(r));
		}
		showList(editing == null);
	}

	private void showList(boolean on)
	{
		list.setVisible(on);
		none.setVisible(on && shown.isEmpty());
		add.setVisible(on);
		editor.setVisible(!on);
		body.revalidate();
		body.repaint();
	}

	private Stack row(RecipeDraft r)
	{
		Stack card = Ui.card(Theme.CARD, null, 4, 6);
		card.add(Txt.small(r.getName(), Theme.TEXT));
		card.add(WrapText.small(RecipeEditor.summary(r), Theme.DIM));
		card.add(Ui.buttons(FlatButton.ghost("Edit", () -> openEditor(r)),
			FlatButton.ghost("Remove", () -> ctl.act(() -> source().remove(r.getId())))));
		return card;
	}

	List<RecipeDraft> shown()
	{
		return shown;
	}

	RecipeDraft editing()
	{
		return editing;
	}

	// ================================================================== editor

	void openEditor(RecipeDraft r)
	{
		editing = r;
		header.setTitle(r.getId() == null ? "New recipe" : "Edit recipe");
		rebuildEditor();
		showList(false);
		scrollTop();
	}

	private void closeEditor()
	{
		editing = null;
		header.setTitle("Custom recipes");
		editor.removeAll();
		showList(true);
	}

	private void rebuildEditor()
	{
		RecipeDraft d = editing;
		editor.removeAll();
		JTextField name = new JTextField(d.getName());
		name.setFont(Theme.small());
		name.getAccessibleContext().setAccessibleName("Recipe name");
		name.getDocument().addDocumentListener(new DocumentListener()
		{
			private void changed()
			{
				editing = new RecipeDraft(editing.getId(), name.getText(), editing.getInputs(), editing.getOutputs(), editing.isFlexible());
			}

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
		editor.add(Txt.small("Name", Theme.LIGHT));
		editor.add(name);
		editor.add(new SectionHeader("Inputs"));
		addLines(d.getInputs(), false);
		editor.add(new SectionHeader("Outputs"));
		addLines(d.getOutputs(), true);

		JCheckBox flexible = Ui.check(new JCheckBox("Amounts vary (use any amount of each)", d.isFlexible()));
		flexible.addActionListener(e -> editing = new RecipeDraft(editing.getId(), editing.getName(), editing.getInputs(),
			editing.getOutputs(), flexible.isSelected()));
		editor.add(flexible);

		editor.add(new SectionHeader("Add an item"));
		Stack results = new Stack(2);
		SearchField search = new SearchField("Search an item…");
		search.onChange(q -> ctl.load("recipeItemSearch", () -> q.trim().length() < 2 ? Collections.<ItemRef>emptyList()
			: ctl.sources().getCatalog().search(q, RESULTS), refs -> showResults(results, refs)));
		editor.add(search);
		editor.add(results);

		String problem = RecipeEditor.problem(d);
		if (problem != null && !(d.getInputs().isEmpty() && d.getOutputs().isEmpty()))
		{
			editor.add(WrapText.small(problem, Theme.YELLOW));
		}
		editor.add(Ui.buttons(FlatButton.primary("Save", this::save), FlatButton.ghost("Cancel", this::closeEditor)));
		editor.revalidate();
		editor.repaint();
	}

	private void addLines(List<RecipeDraft.Line> lines, boolean outputs)
	{
		if (lines.isEmpty())
		{
			editor.add(WrapText.small(outputs ? "No outputs yet: add the item you make." : "No inputs yet: add what you use.", Theme.DIM));
		}
		for (int i = 0; i < lines.size(); i++)
		{
			int index = i;
			RecipeDraft.Line l = lines.get(i);
			JTextField qty = new JTextField(l.getQty(), 4);
			qty.setFont(Theme.small());
			qty.setToolTipText("Amount per batch: 3, 0.2 or 2/3");
			qty.getAccessibleContext().setAccessibleName("Amount of " + l.getItemName());
			qty.getDocument().addDocumentListener(new DocumentListener()
			{
				private void changed()
				{
					editing = RecipeEditorModel.withQty(editing, outputs, index, qty.getText().trim());
				}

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
			FlatButton remove = FlatButton.ghost("Remove", () ->
			{
				editing = RecipeEditorModel.without(editing, outputs, index);
				rebuildEditor();
			});
			editor.add(Ui.row(qty, Txt.small(l.getItemName(), Theme.TEXT), remove, 4));
		}
	}

	private void showResults(Stack results, List<ItemRef> refs)
	{
		results.removeAll();
		for (ItemRef r : refs)
		{
			String name = r.getName() == null ? "Item " + r.getId() : r.getName();
			results.add(Ui.row(null, Txt.small(name, Theme.TEXT), Ui.buttons(
				FlatButton.ghost("Input", () -> addItem(r.getId(), name, false)),
				FlatButton.ghost("Output", () -> addItem(r.getId(), name, true))), 4));
		}
		results.revalidate();
		results.repaint();
	}

	private void addItem(int itemId, String name, boolean output)
	{
		editing = RecipeEditorModel.with(editing, output, new RecipeDraft.Line(itemId, name, "1"));
		rebuildEditor();
	}

	private void save()
	{
		RecipeDraft d = editing;
		String problem = RecipeEditor.problem(d);
		if (problem != null)
		{
			nav.say(problem);
			return;
		}
		closeEditor();
		ctl.act(() -> source().save(d));
	}

	/** Test hook: the source's answer to a save, run inline. */
	ActionResult saveNow(RecipeDraft d)
	{
		return source().save(d);
	}

	/** The editor's edits as pure functions over the immutable draft. */
	static final class RecipeEditorModel
	{
		private RecipeEditorModel()
		{
		}

		static RecipeDraft with(RecipeDraft d, boolean output, RecipeDraft.Line line)
		{
			List<RecipeDraft.Line> in = new ArrayList<>(d.getInputs());
			List<RecipeDraft.Line> out = new ArrayList<>(d.getOutputs());
			List<RecipeDraft.Line> side = output ? out : in;
			side.removeIf(l -> l.getItemId() == line.getItemId());
			side.add(line);
			return new RecipeDraft(d.getId(), d.getName(), Collections.unmodifiableList(in), Collections.unmodifiableList(out), d.isFlexible());
		}

		static RecipeDraft without(RecipeDraft d, boolean output, int index)
		{
			List<RecipeDraft.Line> side = new ArrayList<>(output ? d.getOutputs() : d.getInputs());
			side.remove(index);
			return output ? new RecipeDraft(d.getId(), d.getName(), d.getInputs(), Collections.unmodifiableList(side), d.isFlexible())
				: new RecipeDraft(d.getId(), d.getName(), Collections.unmodifiableList(side), d.getOutputs(), d.isFlexible());
		}

		static RecipeDraft withQty(RecipeDraft d, boolean output, int index, String qty)
		{
			List<RecipeDraft.Line> side = new ArrayList<>(output ? d.getOutputs() : d.getInputs());
			RecipeDraft.Line l = side.get(index);
			side.set(index, new RecipeDraft.Line(l.getItemId(), l.getItemName(), qty));
			return output ? new RecipeDraft(d.getId(), d.getName(), d.getInputs(), Collections.unmodifiableList(side), d.isFlexible())
				: new RecipeDraft(d.getId(), d.getName(), Collections.unmodifiableList(side), d.getOutputs(), d.isFlexible());
		}
	}
}
