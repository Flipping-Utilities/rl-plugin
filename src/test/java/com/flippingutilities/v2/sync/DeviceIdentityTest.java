package com.flippingutilities.v2.sync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public class DeviceIdentityTest
{
	@Test
	public void sameInstallOnAnotherMachineIsAnotherDevice()
	{
		assertEquals(DeviceIdentity.of("install", "m1"), DeviceIdentity.of("install", "m1"));
		assertNotEquals(DeviceIdentity.of("install", "m1"), DeviceIdentity.of("install", "m2"));
		assertNull(DeviceIdentity.of(null, "m1"));
	}

	/** macOS: the hardware UUID out of ioreg's output (B2: the network host name moves with DHCP there). */
	@Test
	public void readsTheMacHardwareUuid()
	{
		String out = "+-o J314sAP  <class IOPlatformExpertDevice, id 0x100000201, registered, matched, active, busy 0 (0 ms), retain 30>\n"
			+ "    {\n"
			+ "      \"IOPlatformSerialNumber\" = \"XXXXXXXXXX\"\n"
			+ "      \"IOPlatformUUID\" = \"0A1B2C3D-4E5F-6071-8293-A4B5C6D7E8F9\"\n"
			+ "      \"model\" = <\"MacBookPro18,3\">\n"
			+ "    }\n";
		assertEquals("0A1B2C3D-4E5F-6071-8293-A4B5C6D7E8F9", DeviceIdentity.ioregPlatformUuid(out));
		assertNull(DeviceIdentity.ioregPlatformUuid("nothing here"));
	}
}
