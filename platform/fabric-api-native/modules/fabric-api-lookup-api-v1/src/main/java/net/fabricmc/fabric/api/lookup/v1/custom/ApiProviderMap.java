package net.fabricmc.fabric.api.lookup.v1.custom;

import net.fabricmc.fabric.impl.lookup.custom.ApiProviderHashMap;

public interface ApiProviderMap<K, V> {
   static <K, V> ApiProviderMap<K, V> create() {
      return new ApiProviderHashMap<>();
   }

   V get(K var1);

   V putIfAbsent(K var1, V var2);
}
