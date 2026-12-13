package com.nobodiiiii.nexus;
import com.nobodiiiii.nexus.bridge.*;
import java.nio.file.*;
import java.util.*;
public final class RegistryAudit {
 static void bootstrap() {
  // Seed the untransformed event listener list through the real Event API.
  // Normal Forge launch supplies this list with its event class transformer.
  new net.minecraftforge.network.NetworkEvent(() -> null).getListenerList();
  new net.minecraftforge.network.NetworkEvent.GatherLoginPayloadsEvent(new ArrayList<>(), false).getListenerList();
  net.minecraft.SharedConstants.tryDetectVersion(); net.minecraft.server.Bootstrap.bootStrap();
 }
}
