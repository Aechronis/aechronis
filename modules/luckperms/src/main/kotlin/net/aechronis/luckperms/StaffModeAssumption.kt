package net.aechronis.luckperms

/**
 * Lets a caller on this thread have its permission checks evaluated as if `/staffmode` were on (Discord has no
 * `/staffmode`). Lives here, not in core, so it ships with a module reload instead of a restart.
 */
object StaffModeAssumption {
    private val assumed = ThreadLocal<Boolean>()

    /** True inside [run]: the permission provider treats the user as having staff mode on. */
    val active: Boolean
        get() = assumed.get() == true

    fun <T> run(action: () -> T): T {
        val previous = assumed.get()
        assumed.set(true)
        try {
            return action()
        } finally {
            if (previous == null) assumed.remove() else assumed.set(previous)
        }
    }
}
