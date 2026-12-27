package org.shipwrights.enderkinesis.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.block.state.BlockState;
import org.shipwrights.enderkinesis.entity.ConstriliarCargo;
import org.shipwrights.enderkinesis.entity.ConstriliarEntity;
import org.spongepowered.asm.mixin.Mixin;

// VS2 refuses a ship block that touches an entity's box. A walker's brain rides inside its body, so it refused cargo.
@Mixin(BlockItem.class)
public abstract class BlockItemConstriliarCargoMixin {
    @WrapMethod(method = "canPlace")
    private boolean enderkinesis$ownBrainIsNoObstacle(BlockPlaceContext context, BlockState state, Operation<Boolean> original) {
        ConstriliarEntity brain = ConstriliarCargo.ownBrainAt(context.getLevel(), context.getClickedPos());
        if (brain == null) return original.call(context, state);
        boolean blocks = brain.blocksBuilding;
        brain.blocksBuilding = false;
        try {
            return original.call(context, state);
        } finally {
            brain.blocksBuilding = blocks;
        }
    }
}
