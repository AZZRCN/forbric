package net.fabricmc.fabric.api.transfer.v1.storage.base;

public record ResourceAmount<T>(T resource, long amount) {
   public ResourceAmount {
   }
}
