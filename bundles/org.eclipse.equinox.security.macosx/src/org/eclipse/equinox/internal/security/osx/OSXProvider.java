/*******************************************************************************
 * Copyright (c) 2008, 2026 IBM Corporation and others.
 *
 * This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License 2.0
 * which accompanies this distribution, and is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Contributors:
 *     IBM Corporation - initial API and implementation
 *     Hannes Wellmann - Replace JNI library with java.lang.foreign
 *******************************************************************************/
package org.eclipse.equinox.internal.security.osx;

import java.lang.foreign.*;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.spec.PBEKeySpec;
import org.eclipse.equinox.internal.security.auth.AuthPlugin;
import org.eclipse.equinox.security.storage.provider.IPreferencesContainer;
import org.eclipse.equinox.security.storage.provider.PasswordProvider;

public class OSXProvider extends PasswordProvider {

	private static final String SERVICE_NAME = "equinox.secure.storage"; //$NON-NLS-1$

	private final String accountName = System.getProperty("user.name"); //$NON-NLS-1$

	/**
	 * Returns the password stored for the given service and account in the default
	 * keychain.
	 *
	 * @throws SecurityException if the password cannot be obtained
	 */
	private static String getPassword(String serviceName, String accountName) {
		try (Arena arena = Arena.ofConfined()) {
			MemorySegment service = arena.allocateFrom(serviceName);
			MemorySegment account = arena.allocateFrom(accountName);
			MemorySegment passwordLength = arena.allocate(KeychainBindings.C_UINT);
			MemorySegment passwordData = arena.allocate(KeychainBindings.C_POINTER);
			int status = KeychainBindings.SecKeychainFindGenericPassword(MemorySegment.NULL, length(service), service, length(account), account, passwordLength, passwordData, MemorySegment.NULL);
			if (status != KeychainBindings.errSecSuccess) {
				throw new SecurityException("Could not obtain password. Result: " + status); //$NON-NLS-1$
			}
			MemorySegment password = passwordData.get(KeychainBindings.C_POINTER, 0).reinterpret(Integer.toUnsignedLong(passwordLength.get(KeychainBindings.C_UINT, 0)));
			try {
				byte[] bytes = password.toArray(ValueLayout.JAVA_BYTE);
				password.fill((byte) 0);
				return new String(bytes, StandardCharsets.UTF_8);
			} finally {
				KeychainBindings.SecKeychainItemFreeContent(MemorySegment.NULL, password);
			}
		}
	}

	/**
	 * Stores the password for the given service and account in the default
	 * keychain, replacing an existing one.
	 *
	 * @throws SecurityException if the password cannot be stored
	 */
	private static void setPassword(String serviceName, String accountName, String password) {
		try (Arena arena = Arena.ofConfined()) {
			MemorySegment service = arena.allocateFrom(serviceName);
			MemorySegment account = arena.allocateFrom(accountName);
			byte[] passwordBytes = password.getBytes(StandardCharsets.UTF_8);
			MemorySegment passwordData = arena.allocateFrom(ValueLayout.JAVA_BYTE, passwordBytes);
			try {
				int status = KeychainBindings.SecKeychainAddGenericPassword(MemorySegment.NULL, length(service), service, length(account), account, passwordBytes.length, passwordData, MemorySegment.NULL);
				if (status == KeychainBindings.errSecDuplicateItem) {
					changePassword(arena, service, account, passwordData);
				} else if (status != KeychainBindings.errSecSuccess) {
					throw new SecurityException("Could not add password. Result: " + status); //$NON-NLS-1$
				}
			} finally {
				passwordData.fill((byte) 0);
			}
		}
	}

	@Override
	public PBEKeySpec getPassword(IPreferencesContainer container, int passwordType) {
		if (accountName == null) {
			return null;
		}
		boolean newPassword = ((passwordType & CREATE_NEW_PASSWORD) != 0);
		boolean passwordChange = ((passwordType & PASSWORD_CHANGE) != 0);

		// simple auth
		if (!newPassword && !passwordChange) {
			try {
				return new PBEKeySpec(getPassword(SERVICE_NAME, accountName).toCharArray());
			} catch (SecurityException e) {
				AuthPlugin.getDefault().logError(OSXProviderMessages.getPasswordError, e);
				return null;
			}
		}

		try {
			byte[] rawPassword = new byte[64];
			new SecureRandom().nextBytes(rawPassword);
			String newPasswordString = Base64.getEncoder().encodeToString(rawPassword);
			// checking again in the retrieval case to minimize possible collisions
			if (!newPassword && !passwordChange) {
				try {
					return new PBEKeySpec(getPassword(SERVICE_NAME, accountName).toCharArray());
				} catch (SecurityException e) {
					// ignore - we have already logged it above
				}
			}
			// encode the data to ensure it's ascii
			setPassword(SERVICE_NAME, accountName, newPasswordString);
			return new PBEKeySpec(newPasswordString.toCharArray());
		} catch (SecurityException e) {
			AuthPlugin.getDefault().logError(OSXProviderMessages.setPasswordError, e);
			return null;
		}
	}

	// --- utility methods ---

	private static void changePassword(Arena arena, MemorySegment service, MemorySegment account, MemorySegment passwordData) {
		MemorySegment itemRef = arena.allocate(KeychainBindings.C_POINTER);
		int status = KeychainBindings.SecKeychainFindGenericPassword(MemorySegment.NULL, length(service), service, length(account), account, MemorySegment.NULL, MemorySegment.NULL, itemRef);
		if (status != KeychainBindings.errSecSuccess) {
			throw new SecurityException("Could not obtain password. Result: " + status); //$NON-NLS-1$
		}
		MemorySegment item = itemRef.get(KeychainBindings.C_POINTER, 0);
		try {
			status = KeychainBindings.SecKeychainItemModifyAttributesAndData(item, MemorySegment.NULL, (int) passwordData.byteSize(), passwordData);
		} finally {
			KeychainBindings.CFRelease(item);
		}
		if (status != KeychainBindings.errSecSuccess) {
			throw new SecurityException("Could not change password. Result: " + status); //$NON-NLS-1$
		}
	}

	/** Returns the length of the NUL-terminated string in bytes, without the NUL. */
	private static int length(MemorySegment string) {
		return (int) string.byteSize() - 1;
	}
}
