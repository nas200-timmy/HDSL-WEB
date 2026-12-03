package org.hdsl.studio.provider;

/** Providers that take existing assets as input resolve bytes through this. */
public interface AssetResolver {

    /** @return raw bytes of the asset, or null when unknown. */
    byte[] resolve(String assetId) throws Exception;
}
