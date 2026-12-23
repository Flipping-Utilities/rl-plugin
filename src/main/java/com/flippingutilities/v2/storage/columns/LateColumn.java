package com.flippingutilities.v2.storage.columns;

/**
 * A column whose values are only needed for the rows a read wants: values of other rows are passed over when the next
 * wanted one comes, and a column no wanted row needs is never decompressed.
 */
final class LateColumn
{
	private final GroupIn g;
	private final Column column;
	private ColumnIn in;
	private int owed;

	LateColumn(GroupIn g, Column column)
	{
		this.g = g;
		this.column = column;
	}

	/** The row being read isn't wanted: its {@code n} values here are passed over. */
	void pass(int n)
	{
		owed += n;
	}

	private ColumnIn in()
	{
		if (in == null)
		{
			in = g.at(column);
		}
		if (owed > 0)
		{
			in.skip(owed);
			owed = 0;
		}
		return in;
	}

	long num()
	{
		return in().num();
	}

	int size()
	{
		return in().size();
	}

	String text()
	{
		return g.texts[size()];
	}
}
