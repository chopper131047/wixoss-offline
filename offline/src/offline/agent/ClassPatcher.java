package offline.agent;

import jdk.internal.org.objectweb.asm.ClassReader;
import jdk.internal.org.objectweb.asm.ClassVisitor;
import jdk.internal.org.objectweb.asm.ClassWriter;
import jdk.internal.org.objectweb.asm.MethodVisitor;
import jdk.internal.org.objectweb.asm.Opcodes;
import offline.common.OfflineConfig;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;

/**
 * Lightweight, branch-free ASM transformer using JDK 21's built-in ASM.
 * Keeps all stack-map frames intact (COMPUTE_MAXS only) to avoid VerifyError.
 */
public final class ClassPatcher implements ClassFileTransformer {

    private static final String HOOKS = "offline/agent/OfflineHooks";

    @Override
    public byte[] transform(
            ClassLoader loader,
            String className,
            Class<?> classBeingRedefined,
            ProtectionDomain protectionDomain,
            byte[] classfileBuffer) {
        if (className == null || !className.startsWith("open/batoru/")) {
            return null;
        }
        try {
            switch (className) {
                case "open/batoru/networking/connection/ConnectionAttempt":
                case "open/batoru/networking/NetworkReceiver":
                    return patchServerHost(classfileBuffer);

                case "open/batoru/Log":
                    return patchLogPath(classfileBuffer);

                case "open/batoru/ui/WindowController":
                    return patchWindowController(classfileBuffer);

                case "open/batoru/Main":
                    return patchMain(classfileBuffer);

                case "open/batoru/core/gameplay/GameAction":
                    return patchGameAction(classfileBuffer);

                case "open/batoru/core/gameplay/ActionQueue":
                    return patchActionQueue(classfileBuffer);

                case "open/batoru/core/gameplay/actions/ActionShuffleDeck":
                    return patchActionShuffleDeck(classfileBuffer);

                case "open/batoru/core/gameplay/actions/ActionRequestInfoDeck":
                    return patchActionRequestInfoDeck(classfileBuffer);

                case "open/batoru/core/gameplay/actions/ActionManualGrow":
                    return patchActionManualGrow(classfileBuffer);

                case "open/batoru/core/gameplay/actions/ActionAttach":
                    return patchActionAttach(classfileBuffer);

                case "open/batoru/core/gameplay/CardIndex":
                    return patchCardIndex(classfileBuffer);

                case "open/batoru/data/ability/CardAbilities":
                    return patchCardAbilities(classfileBuffer);

                default:
                    return null;
            }
        } catch (Throwable t) {
            System.err.println("[OfflineAgent] Failed to transform " + className + ": " + t);
            t.printStackTrace();
            return null;
        }
    }

    /** Replaces hardcoded remote IP "51.68.136.140" with target offline host (127.0.0.1). */
    public static byte[] patchServerHost(byte[] bytes) {
        final String targetHost = OfflineConfig.getTargetHost();
        ClassReader cr = new ClassReader(bytes);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                MethodVisitor mv = super.visitMethod(access, name, desc, sig, ex);
                return new MethodVisitor(Opcodes.ASM9, mv) {
                    @Override
                    public void visitLdcInsn(Object value) {
                        if (OfflineConfig.ORIG_HOST_IP.equals(value)) {
                            super.visitLdcInsn(targetHost);
                        } else {
                            super.visitLdcInsn(value);
                        }
                    }
                };
            }
        }, 0);
        return cw.toByteArray();
    }

    /** Redirects lastgame.log to per-client log file when openbatoru.offline.logFile is set. */
    public static byte[] patchLogPath(byte[] bytes) {
        final String logFile = System.getProperty(OfflineConfig.PROP_LOG_FILE, "");
        if (logFile.isEmpty()) return null;
        ClassReader cr = new ClassReader(bytes);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                MethodVisitor mv = super.visitMethod(access, name, desc, sig, ex);
                return new MethodVisitor(Opcodes.ASM9, mv) {
                    @Override
                    public void visitLdcInsn(Object value) {
                        if ("lastgame.log".equals(value)) {
                            super.visitLdcInsn(logFile);
                        } else {
                            super.visitLdcInsn(value);
                        }
                    }
                };
            }
        }, 0);
        return cw.toByteArray();
    }

    /** Prevents dual-window offline instances from overwriting user's normal settings.cfg window geometry. */
    public static byte[] patchWindowController(byte[] bytes) {
        if (System.getProperty(OfflineConfig.PROP_WIN_W) == null) return null;
        ClassReader cr = new ClassReader(bytes);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                MethodVisitor mv = super.visitMethod(access, name, desc, sig, ex);
                if ("saveWindowPosition".equals(name) || "loadWindowPosition".equals(name)) {
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitLdcInsn(Object value) {
                            if ("1".equals(value)) {
                                super.visitLdcInsn("__OFFLINE_SKIP__");
                            } else {
                                super.visitLdcInsn(value);
                            }
                        }
                    };
                }
                return mv;
            }
        }, 0);
        return cw.toByteArray();
    }

    /** Calls OfflineHooks.onMainStarted(stage) at the end of Main.start(Stage). */
    public static byte[] patchMain(byte[] bytes) {
        ClassReader cr = new ClassReader(bytes);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                MethodVisitor mv = super.visitMethod(access, name, desc, sig, ex);
                if ("start".equals(name) && "(Ljavafx/stage/Stage;)V".equals(desc)) {
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitInsn(int opcode) {
                            if (opcode == Opcodes.RETURN) {
                                super.visitVarInsn(Opcodes.ALOAD, 1);
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS,
                                        "onMainStarted", "(Ljavafx/stage/Stage;)V", false);
                            }
                            super.visitInsn(opcode);
                        }
                    };
                }
                return mv;
            }
        }, 0);
        return cw.toByteArray();
    }

    /** Hooks GameAction.requestData(int) and GameAction.setAsCompleted(). */
    public static byte[] patchGameAction(byte[] bytes) {
        ClassReader cr = new ClassReader(bytes);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                MethodVisitor mv = super.visitMethod(access, name, desc, sig, ex);
                if ("requestData".equals(name) && "(I)V".equals(desc)) {
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            super.visitVarInsn(Opcodes.ALOAD, 0);
                            super.visitVarInsn(Opcodes.ILOAD, 1);
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS,
                                    "onBeforeRequestData", "(Lopen/batoru/core/gameplay/GameAction;I)V", false);
                        }
                    };
                }
                if ("setAsCompleted".equals(name) && "()V".equals(desc)) {
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            super.visitVarInsn(Opcodes.ALOAD, 0);
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS,
                                    "onActionCompleted", "(Lopen/batoru/core/gameplay/GameAction;)V", false);
                        }
                    };
                }
                return mv;
            }
        }, 0);
        return cw.toByteArray();
    }

    /** Calls OfflineHooks.onActionQueued(action, orderId) in ActionQueue.internalAddAction. */
    public static byte[] patchActionQueue(byte[] bytes) {
        ClassReader cr = new ClassReader(bytes);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                MethodVisitor mv = super.visitMethod(access, name, desc, sig, ex);
                if ("internalAddAction".equals(name)
                        && "(ILopen/batoru/core/gameplay/GameAction;Z)V".equals(desc)) {
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            super.visitVarInsn(Opcodes.ILOAD, 1);
                            super.visitVarInsn(Opcodes.ALOAD, 2);
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS,
                                    "onActionQueued", "(ILopen/batoru/core/gameplay/GameAction;)V", false);
                        }
                    };
                }
                return mv;
            }
        }, 0);
        return cw.toByteArray();
    }

    /** Notifies server when ActionShuffleDeck.dispatch runs so server shuffles the authoritative deck. */
    public static byte[] patchActionShuffleDeck(byte[] bytes) {
        ClassReader cr = new ClassReader(bytes);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                MethodVisitor mv = super.visitMethod(access, name, desc, sig, ex);
                if ("dispatch".equals(name) && "()V".equals(desc)) {
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            super.visitVarInsn(Opcodes.ALOAD, 0);
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS,
                                    "onShuffleDeckDispatch", "(Ljava/lang/Object;)V", false);
                        }
                    };
                }
                return mv;
            }
        }, 0);
        return cw.toByteArray();
    }

    /** Notifies server when ActionRequestInfoDeck.dispatch runs so server knows role/count/position for RQDINFO. */
    public static byte[] patchActionRequestInfoDeck(byte[] bytes) {
        ClassReader cr = new ClassReader(bytes);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                MethodVisitor mv = super.visitMethod(access, name, desc, sig, ex);
                if ("dispatch".equals(name) && "()V".equals(desc)) {
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            super.visitVarInsn(Opcodes.ALOAD, 0);
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS,
                                    "onRequestInfoDeckDispatch", "(Lopen/batoru/core/gameplay/GameAction;)V", false);
                        }
                    };
                }
                return mv;
            }
        }, 0);
        return cw.toByteArray();
    }

    /** Notifies server of cardIndexNextLRIG when ActionManualGrow.dispatch runs. */
    public static byte[] patchActionManualGrow(byte[] bytes) {
        ClassReader cr = new ClassReader(bytes);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                MethodVisitor mv = super.visitMethod(access, name, desc, sig, ex);
                if ("dispatch".equals(name) && "()V".equals(desc)) {
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            super.visitVarInsn(Opcodes.ALOAD, 0);
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS,
                                    "onManualGrowDispatch", "(Lopen/batoru/core/gameplay/GameAction;)V", false);
                        }
                    };
                }
                return mv;
            }
        }, 0);
        return cw.toByteArray();
    }

    /** Captures source CardLocation in ActionAttach(CardIndex target, CardLocation loc, CardUnderType). */
    public static byte[] patchActionAttach(byte[] bytes) {
        ClassReader cr = new ClassReader(bytes);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                MethodVisitor mv = super.visitMethod(access, name, desc, sig, ex);
                if ("<init>".equals(name)
                        && "(Lopen/batoru/core/gameplay/CardIndex;Lopen/batoru/core/gameplay/GameConst$CardLocation;Lopen/batoru/core/gameplay/GameConst$CardUnderType;)V".equals(desc)) {
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitInsn(int opcode) {
                            if (opcode == Opcodes.RETURN) {
                                super.visitVarInsn(Opcodes.ALOAD, 0);
                                super.visitVarInsn(Opcodes.ALOAD, 1);
                                super.visitVarInsn(Opcodes.ALOAD, 2);
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS,
                                        "onActionAttachInit",
                                        "(Lopen/batoru/core/gameplay/GameAction;Lopen/batoru/core/gameplay/CardIndex;Lopen/batoru/core/gameplay/GameConst$CardLocation;)V",
                                        false);
                            }
                            super.visitInsn(opcode);
                        }
                    };
                }
                return mv;
            }
        }, 0);
        return cw.toByteArray();
    }

    /** Tracks card zone transitions so server authoritative zone lists never drift. */
    public static byte[] patchCardIndex(byte[] bytes) {
        ClassReader cr = new ClassReader(bytes);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                MethodVisitor mv = super.visitMethod(access, name, desc, sig, ex);
                if ("setLocation".equals(name)
                        && "(Lopen/batoru/core/gameplay/GameConst$CardLocation;)V".equals(desc)) {
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            super.visitVarInsn(Opcodes.ALOAD, 0);
                            super.visitVarInsn(Opcodes.ALOAD, 1);
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS,
                                    "onCardLocationChanging",
                                    "(Lopen/batoru/core/gameplay/CardIndex;Lopen/batoru/core/gameplay/GameConst$CardLocation;)V",
                                    false);
                        }
                    };
                }
                return mv;
            }
        }, 0);
        return cw.toByteArray();
    }

    /**
     * Captures exact parameters on the 13 CardAbilities methods whose client bytecode discards
     * role/count/location before creating server-dependent GameActions.
     */
    public static byte[] patchCardAbilities(byte[] bytes) {
        ClassReader cr = new ClassReader(bytes);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                MethodVisitor mv = super.visitMethod(access, name, desc, sig, ex);

                // 1. draw(GamePlayerRole, int)
                if ("draw".equals(name) && "(Lopen/batoru/core/Game$GamePlayerRole;I)Lopen/batoru/data/DataTable;".equals(desc)) {
                    return entryHook(mv, m -> {
                        m.visitVarInsn(Opcodes.ALOAD, 1);
                        m.visitVarInsn(Opcodes.ILOAD, 2);
                        m.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS, "captureDraw",
                                "(Lopen/batoru/core/Game$GamePlayerRole;I)V", false);
                    });
                }
                // 2. trash(GamePlayerRole, CardLocation)
                if ("trash".equals(name) && "(Lopen/batoru/core/Game$GamePlayerRole;Lopen/batoru/core/gameplay/GameConst$CardLocation;)Lopen/batoru/core/gameplay/CardIndex;".equals(desc)) {
                    return entryHook(mv, m -> {
                        m.visitVarInsn(Opcodes.ALOAD, 1);
                        m.visitVarInsn(Opcodes.ALOAD, 2);
                        m.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS, "captureZonePop",
                                "(Ljava/lang/Object;Lopen/batoru/core/gameplay/GameConst$CardLocation;)V", false);
                    });
                }
                // 3. trash(CardLocation, int)
                if ("trash".equals(name) && "(Lopen/batoru/core/gameplay/GameConst$CardLocation;I)Lopen/batoru/data/DataTable;".equals(desc)) {
                    return entryHook(mv, m -> {
                        m.visitVarInsn(Opcodes.ALOAD, 0);
                        m.visitVarInsn(Opcodes.ALOAD, 1);
                        m.visitVarInsn(Opcodes.ILOAD, 2);
                        m.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS, "captureTrashMulti",
                                "(Lopen/batoru/data/ability/CardAbilities;Lopen/batoru/core/gameplay/GameConst$CardLocation;I)V", false);
                    });
                }
                // 4. millDeckUntil(GamePlayerRole, CardFunctionalConditionalHandler)
                if ("millDeckUntil".equals(name) && desc.startsWith("(Lopen/batoru/core/Game$GamePlayerRole;")) {
                    return entryHook(mv, m -> {
                        m.visitVarInsn(Opcodes.ALOAD, 1);
                        m.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS, "captureMillUntil",
                                "(Lopen/batoru/core/Game$GamePlayerRole;)V", false);
                    });
                }
                // 5. look(GamePlayerRole, CardLocation, ZonePosition)
                if ("look".equals(name) && "(Lopen/batoru/core/Game$GamePlayerRole;Lopen/batoru/core/gameplay/GameConst$CardLocation;Lopen/batoru/game/Zone$ZonePosition;)Lopen/batoru/core/gameplay/CardIndex;".equals(desc)) {
                    return entryHook(mv, m -> {
                        m.visitVarInsn(Opcodes.ALOAD, 0);
                        m.visitVarInsn(Opcodes.ALOAD, 1);
                        m.visitVarInsn(Opcodes.ALOAD, 2);
                        m.visitVarInsn(Opcodes.ALOAD, 3);
                        m.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS, "captureLook",
                                "(Lopen/batoru/data/ability/CardAbilities;Lopen/batoru/core/Game$GamePlayerRole;Lopen/batoru/core/gameplay/GameConst$CardLocation;Lopen/batoru/game/Zone$ZonePosition;)V", false);
                    });
                }
                // 6. look(int, GamePlayerRole, CardLocation)
                if ("look".equals(name) && "(ILopen/batoru/core/Game$GamePlayerRole;Lopen/batoru/core/gameplay/GameConst$CardLocation;)V".equals(desc)) {
                    return entryHook(mv, m -> {
                        m.visitVarInsn(Opcodes.ALOAD, 0);
                        m.visitVarInsn(Opcodes.ILOAD, 1);
                        m.visitVarInsn(Opcodes.ALOAD, 2);
                        m.visitVarInsn(Opcodes.ALOAD, 3);
                        m.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS, "captureLookMulti",
                                "(Lopen/batoru/data/ability/CardAbilities;ILopen/batoru/core/Game$GamePlayerRole;Lopen/batoru/core/gameplay/GameConst$CardLocation;)V", false);
                    });
                }
                // 7. reveal(GamePlayerRole, CardLocation, ZonePosition, boolean)
                if ("reveal".equals(name) && "(Lopen/batoru/core/Game$GamePlayerRole;Lopen/batoru/core/gameplay/GameConst$CardLocation;Lopen/batoru/game/Zone$ZonePosition;Z)Lopen/batoru/core/gameplay/CardIndex;".equals(desc)) {
                    return entryHook(mv, m -> {
                        m.visitVarInsn(Opcodes.ALOAD, 1);
                        m.visitVarInsn(Opcodes.ALOAD, 2);
                        m.visitVarInsn(Opcodes.ALOAD, 3);
                        m.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS, "captureReveal",
                                "(Lopen/batoru/core/Game$GamePlayerRole;Lopen/batoru/core/gameplay/GameConst$CardLocation;Lopen/batoru/game/Zone$ZonePosition;)V", false);
                    });
                }
                // 8. reveal(int, GamePlayerRole, CardLocation, boolean)
                if ("reveal".equals(name) && "(ILopen/batoru/core/Game$GamePlayerRole;Lopen/batoru/core/gameplay/GameConst$CardLocation;Z)I".equals(desc)) {
                    return entryHook(mv, m -> {
                        m.visitVarInsn(Opcodes.ILOAD, 1);
                        m.visitVarInsn(Opcodes.ALOAD, 2);
                        m.visitVarInsn(Opcodes.ALOAD, 3);
                        m.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS, "captureRevealMulti",
                                "(ILopen/batoru/core/Game$GamePlayerRole;Lopen/batoru/core/gameplay/GameConst$CardLocation;)V", false);
                    });
                }
                // 9. addToHand(GamePlayerRole, CardLocation)
                if ("addToHand".equals(name) && "(Lopen/batoru/core/Game$GamePlayerRole;Lopen/batoru/core/gameplay/GameConst$CardLocation;)Z".equals(desc)) {
                    return entryHook(mv, m -> {
                        m.visitVarInsn(Opcodes.ALOAD, 1);
                        m.visitVarInsn(Opcodes.ALOAD, 2);
                        m.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS, "captureZonePop",
                                "(Ljava/lang/Object;Lopen/batoru/core/gameplay/GameConst$CardLocation;)V", false);
                    });
                }
                // 10. enerCharge(GamePlayerRole, int, boolean)
                if ("enerCharge".equals(name) && "(Lopen/batoru/core/Game$GamePlayerRole;IZ)Lopen/batoru/data/DataTable;".equals(desc)) {
                    return entryHook(mv, m -> {
                        m.visitVarInsn(Opcodes.ALOAD, 1);
                        m.visitVarInsn(Opcodes.ILOAD, 2);
                        m.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS, "captureEnerCharge",
                                "(Lopen/batoru/core/Game$GamePlayerRole;I)V", false);
                    });
                }
                // 11. putInEner(GamePlayerRole, CardLocation)
                if ("putInEner".equals(name) && "(Lopen/batoru/core/Game$GamePlayerRole;Lopen/batoru/core/gameplay/GameConst$CardLocation;)Z".equals(desc)) {
                    return entryHook(mv, m -> {
                        m.visitVarInsn(Opcodes.ALOAD, 1);
                        m.visitVarInsn(Opcodes.ALOAD, 2);
                        m.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS, "captureZonePop",
                                "(Ljava/lang/Object;Lopen/batoru/core/gameplay/GameConst$CardLocation;)V", false);
                    });
                }
                // 12. putInCheckZone(GamePlayerRole, CardLocation, ZonePosition)
                if ("putInCheckZone".equals(name) && "(Lopen/batoru/core/Game$GamePlayerRole;Lopen/batoru/core/gameplay/GameConst$CardLocation;Lopen/batoru/game/Zone$ZonePosition;)Lopen/batoru/core/gameplay/CardIndex;".equals(desc)) {
                    return entryHook(mv, m -> {
                        m.visitVarInsn(Opcodes.ALOAD, 1);
                        m.visitVarInsn(Opcodes.ALOAD, 2);
                        m.visitVarInsn(Opcodes.ALOAD, 3);
                        m.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS, "captureCheckZone",
                                "(Lopen/batoru/core/Game$GamePlayerRole;Lopen/batoru/core/gameplay/GameConst$CardLocation;Lopen/batoru/game/Zone$ZonePosition;)V", false);
                    });
                }
                // 13. shuffleLifeCloth()
                if ("shuffleLifeCloth".equals(name) && "()V".equals(desc)) {
                    return entryHook(mv, m -> {
                        m.visitVarInsn(Opcodes.ALOAD, 0);
                        m.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS, "captureShuffleLifeCloth",
                                "(Lopen/batoru/data/ability/CardAbilities;)V", false);
                    });
                }

                return mv;
            }
        }, 0);
        return cw.toByteArray();
    }

    private interface CodeEmitter {
        void emit(MethodVisitor mv);
    }

    private static MethodVisitor entryHook(MethodVisitor mv, CodeEmitter emitter) {
        return new MethodVisitor(Opcodes.ASM9, mv) {
            @Override
            public void visitCode() {
                super.visitCode();
                emitter.emit(mv);
            }
        };
    }
}
