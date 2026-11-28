package org.shipwrights.enderkinesis.entity

/** One-shot clips laid over a base loop. The gape window (seconds) is where the mouth is open and Drake Breath leaks. */
enum class VoidDrakeAction(
    val base: Base,
    val seconds: Float,
    val gapeStart: Float = NO_GAPE,
    val gapeEnd: Float = NO_GAPE,
    /** Index of this clip's mouth-corner table in [VoidDrakePoseData], or -1 when it does not leak. */
    val leakClip: Int = -1,
) {
    NONE(Base.ANY, 0f),
    FLYING_BITE_LEFT(
        Base.FLYING, BITE_SECONDS, VoidDrakePoseData.FLYING_BITE_LEFT_GAPE_START, VoidDrakePoseData.FLYING_BITE_LEFT_GAPE_END, 0,
    ),
    FLYING_BITE_RIGHT(
        Base.FLYING, BITE_SECONDS, VoidDrakePoseData.FLYING_BITE_RIGHT_GAPE_START, VoidDrakePoseData.FLYING_BITE_RIGHT_GAPE_END, 1,
    ),
    SITTING_BITE_LEFT(
        Base.SITTING, BITE_SECONDS, VoidDrakePoseData.SITTING_BITE_LEFT_GAPE_START, VoidDrakePoseData.SITTING_BITE_LEFT_GAPE_END, 2,
    ),
    SITTING_BITE_RIGHT(
        Base.SITTING, BITE_SECONDS, VoidDrakePoseData.SITTING_BITE_RIGHT_GAPE_START, VoidDrakePoseData.SITTING_BITE_RIGHT_GAPE_END, 3,
    ),
    STANDING_YAWN(
        Base.STANDING, IDLE_SECONDS, VoidDrakePoseData.STANDING_IDLE1_GAPE_START, VoidDrakePoseData.STANDING_IDLE1_GAPE_END, 4,
    ),
    STANDING_SNIFF(Base.STANDING, IDLE_SECONDS),
    STANDING_SCRATCH(Base.STANDING, IDLE_SECONDS),
    SITTING_HORN_TWITCH(Base.SITTING, IDLE_SECONDS),
    SITTING_WING_RUFFLE(Base.SITTING, IDLE_SECONDS),
    SITTING_LOOK_AROUND(Base.SITTING, IDLE_SECONDS),
    BREATH(Base.SITTING, IDLE_SECONDS, VoidDrakePoseData.SITTING_BREATH_GAPE_START, VoidDrakePoseData.SITTING_BREATH_GAPE_END);

    enum class Base { ANY, FLYING, STANDING, SITTING }

    val ticks: Int get() = Math.round(seconds * TICKS_PER_SECOND)

    val isBite: Boolean get() = this == FLYING_BITE_LEFT || this == FLYING_BITE_RIGHT || this == SITTING_BITE_LEFT || this == SITTING_BITE_RIGHT

    /** Tick of the snap, when the bite takes its piece: the end of the gape. */
    val snapTick: Int get() = Math.round(gapeEnd * TICKS_PER_SECOND)

    companion object {
        val STANDING_IDLES = listOf(STANDING_YAWN, STANDING_SNIFF, STANDING_SCRATCH)
        val SITTING_IDLES = listOf(SITTING_HORN_TWITCH, SITTING_WING_RUFFLE, SITTING_LOOK_AROUND)

        fun of(id: Int): VoidDrakeAction = entries.getOrElse(id) { NONE }
    }
}

private const val NO_GAPE = -1f
private const val BITE_SECONDS = 2f
private const val IDLE_SECONDS = 2f
private const val TICKS_PER_SECOND = 20f
