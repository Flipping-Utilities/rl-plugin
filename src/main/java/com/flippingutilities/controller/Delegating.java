package com.flippingutilities.controller;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.function.Supplier;

/**
 * An interface implementation that forwards every call to whatever {@code current} returns at that moment. The
 * sidebar's sources are built once, while what backs them (2.0's runtime and its Unresolved service) starts and stops
 * with the classic switch and the history folder.
 */
final class Delegating
{
	private Delegating()
	{
	}

	static <T> T of(Class<T> type, Supplier<? extends T> current)
	{
		InvocationHandler h = (proxy, method, args) ->
		{
			if (method.getDeclaringClass() == Object.class)
			{
				switch (method.getName())
				{
					case "equals":
						return proxy == args[0];
					case "hashCode":
						return System.identityHashCode(proxy);
					default:
						return "Delegating " + type.getSimpleName();
				}
			}
			try
			{
				return method.invoke(current.get(), args);
			}
			catch (InvocationTargetException e)
			{
				throw e.getCause();
			}
		};
		return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, h));
	}
}
