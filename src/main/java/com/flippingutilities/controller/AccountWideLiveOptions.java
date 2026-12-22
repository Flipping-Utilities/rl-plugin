package com.flippingutilities.controller;

import com.flippingutilities.model.AccountWideData;
import com.flippingutilities.model.Option;
import com.flippingutilities.v2.ingame.LiveOptions;

import java.util.Collections;
import java.util.List;

/** The live loop's options from the 1.x account-wide data (the default until the profile's options replace it). */
final class AccountWideLiveOptions implements LiveOptions
{
	private final FlippingPlugin plugin;

	AccountWideLiveOptions(FlippingPlugin plugin)
	{
		this.plugin = plugin;
	}

	@Override
	public List<Option> options()
	{
		DataHandler data = plugin.getDataHandler();
		AccountWideData wide = data == null ? null : data.viewAccountWideData();
		return wide == null ? Collections.emptyList() : wide.getOptions();
	}

	@Override
	public String takeInstaMigrationNotice()
	{
		DataHandler data = plugin.getDataHandler();
		AccountWideData wide = data == null ? null : data.viewAccountWideData();
		if (wide == null || !wide.isPendingInstaMigrationNotice())
		{
			return null;
		}
		wide.setPendingInstaMigrationNotice(false);
		data.markDataAsHavingChanged(FlippingPlugin.ACCOUNT_WIDE);
		return wide.getInstaMigrationNotice();
	}
}
