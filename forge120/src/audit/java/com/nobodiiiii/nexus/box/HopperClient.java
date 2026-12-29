package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.BlockBoxProxyBridgeTest;
import com.nobodiiiii.nexus.Nexus;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.TagParser;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraftforge.items.VanillaInventoryCodeHooks;
import org.apache.commons.lang3.tuple.Pair;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.Arrays;
import static com.nobodiiiii.nexus.box.HopperViewAudit.*;

public final class HopperClient {
    static ItemStack fromInventory(Sample sample,int count) throws Exception {
        if (!sample.foreign()) return sample.stack(count,false);
        // Created independently from the proxy. A pre-existing inventory need
        // not share this session's image key or compound key order.
        var stack=new ItemStack(Nexus.UNAVAILABLE_ITEM.get(),count);
        var tag=stack.getOrCreateTag();
        tag.putString("NexusOriginalId",sample.id());
        tag.putInt("NexusItemFormat",1);
        tag.putString("NexusItemView",ICON);
        if (sample.limit()!=64) tag.putInt("NexusItemLimit",sample.limit());
        tag.putString("NexusUnavailableItem",TagParser.parseTag(sample.unit().identity().payload().toString()).toString());
        sample.verify(stack,count,true);
        return stack;
    }
    // The development classpath has no capability token transformer. Invoke the body
    // of the real Forge hook after its Optional has resolved the same public handler.
    private static Method hook(String name) {
        var method=Arrays.stream(VanillaInventoryCodeHooks.class.getDeclaredMethods())
            .filter(m -> m.getName().startsWith("lambda$"+name+"Hook$") && m.getParameterCount()==2)
            .findFirst().orElseThrow();
        method.setAccessible(true);
        return method;
    }

    private static void hopper(HopperViewAudit exchange,Sample sample,Scenario scenario,boolean insert,boolean accept) throws Exception {
        var pos=BlockPos.of(POS);
        var hopper=new HopperBlockEntity(insert ? pos.south() : pos.below(),Blocks.HOPPER.defaultBlockState());
        var proxy=new ZoneProxyBlockEntity(pos,Nexus.ZONE_PROXY.get().defaultBlockState());
        proxy.virtual(exchange,null);
        var side=(insert ? Direction.SOUTH : Direction.DOWN).get3DDataValue();
        check(proxy.exposes(side,1),"Wrong hopper face");
        var port=proxy.port(side).items.orElseThrow(AssertionError::new);
        int start=insert ? Math.min(3,sample.limit()) : scenario==Scenario.MERGE ? 1 : 0;
        hopper.setItem(0,scenario==Scenario.PUSH ? fromInventory(sample,start) : sample.stack(start,sample.foreign()));
        try {
            exchange.token=exchange.session.describe(POS).provider();
            check(exchange.token!=0,"Descriptor refused "+exchange.session.stats());
            var method=hook(insert ? "insert" : "extract");
            boolean moved=(Boolean)method.invoke(null,hopper,Pair.of(port,proxy));
            check(moved==accept,"Unexpected "+scenario+" result for "+sample.id());
            sample.verify(hopper.getItem(0),start+(accept ? insert ? -1 : 1 : 0),sample.foreign());
            for (int i=1;i<hopper.getContainerSize();i++) check(hopper.getItem(i).isEmpty(),"Spurious extra stack");
        } finally { exchange.session.exit(); }
    }

    public static void main(String[] args) throws Exception {
        System.setProperty("nexus.instanceId","hopper-audit");
        BlockBoxProxyBridgeTest.bootstrap();
        BlockBoxProxyBridgeTest.registerProxy();
        check(Nexus.VERSION.equals("1.20.1"),"Expected Forge registry");
        caller(Path.of(args[0]),Path.of(args[1]),HopperClient::hopper);
    }
}
