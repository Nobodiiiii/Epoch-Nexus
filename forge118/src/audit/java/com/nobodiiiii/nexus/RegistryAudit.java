package com.nobodiiiii.nexus;
import com.nobodiiiii.nexus.bridge.*;
import java.nio.file.*;
import java.util.*;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraftforge.registries.ForgeRegistries;
import net.minecraftforge.registries.ForgeRegistry;
public final class RegistryAudit {
 public static void registerItem(String name, Item item) {
  var registry=(ForgeRegistry<Item>) ForgeRegistries.ITEMS;
  registry.register(item.setRegistryName(ResourceLocation.tryParse(name)));
 }
 static void bootstrap() {
  // Seed the untransformed event listener list through the real Event API.
  // Normal Forge launch supplies this list with its event class transformer.
  new net.minecraftforge.network.NetworkEvent(() -> null).getListenerList();
  new net.minecraftforge.network.NetworkEvent.GatherLoginPayloadsEvent(new ArrayList<>(), false).getListenerList();
  net.minecraft.SharedConstants.tryDetectVersion(); net.minecraft.server.Bootstrap.bootStrap();
 }
}
