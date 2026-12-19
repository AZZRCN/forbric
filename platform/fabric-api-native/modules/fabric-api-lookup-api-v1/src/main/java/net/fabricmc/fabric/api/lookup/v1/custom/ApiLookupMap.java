package net.fabricmc.fabric.api.lookup.v1.custom;

import java.util.Objects;
import net.fabricmc.fabric.impl.lookup.custom.ApiLookupMapImpl;
import net.minecraft.resources.Identifier;

public interface ApiLookupMap<L> extends Iterable<L> {
   static <L> ApiLookupMap<L> create(ApiLookupMap.LookupConstructor<L> lookupConstructor) {
      Objects.requireNonNull(lookupConstructor, "Lookup factory may not be null.");
      return new ApiLookupMapImpl<>(lookupConstructor);
   }

   L getLookup(Identifier var1, Class<?> var2, Class<?> var3);

   @Deprecated(forRemoval = true)
   static <L> ApiLookupMap<L> create(ApiLookupMap.LookupFactory<L> lookupFactory) {
      return create((id, apiClass, contextClass) -> lookupFactory.get(apiClass, contextClass));
   }

   @FunctionalInterface
   interface LookupConstructor<L> {
      L get(Identifier var1, Class<?> var2, Class<?> var3);
   }

   @Deprecated(forRemoval = true)
   interface LookupFactory<L> {
      L get(Class<?> var1, Class<?> var2);
   }
}
