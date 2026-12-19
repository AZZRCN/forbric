package net.fabricmc.fabric.api.transfer.v1.item;

import com.mojang.serialization.Codec;
import java.util.Objects;
import net.fabricmc.fabric.api.transfer.v1.storage.TransferVariant;
import net.fabricmc.fabric.impl.transfer.VariantCodecs;
import net.fabricmc.fabric.impl.transfer.item.ItemVariantImpl;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ItemLike;

public interface ItemVariant extends TransferVariant<Item> {
   Codec<ItemVariant> CODEC = VariantCodecs.ITEM_CODEC;
   StreamCodec<RegistryFriendlyByteBuf, ItemVariant> PACKET_CODEC = VariantCodecs.ITEM_PACKET_CODEC;

   static ItemVariant blank() {
      return of(Items.AIR);
   }

   static ItemVariant of(ItemStack stack) {
      return of(stack.getItem(), stack.getComponentsPatch());
   }

   static ItemVariant of(ItemLike item) {
      return of(item, DataComponentPatch.EMPTY);
   }

   static ItemVariant of(ItemLike item, DataComponentPatch components) {
      return ItemVariantImpl.of(item.asItem(), components);
   }

   default boolean matches(ItemStack stack) {
      return this.isOf(stack.getItem()) && Objects.equals(stack.getComponentsPatch(), this.getComponentsPatch());
   }

   default Item getItem() {
      return this.getObject();
   }

   default Holder<Item> typeHolder() {
      return this.getItem().builtInRegistryHolder();
   }

   default ItemStack toStack() {
      return this.toStack(1);
   }

   default ItemStack toStack(int count) {
      return this.isBlank() ? ItemStack.EMPTY : new ItemStack(this.typeHolder(), count, this.getComponentsPatch());
   }

   ItemVariant withComponents(DataComponentPatch var1);
}
