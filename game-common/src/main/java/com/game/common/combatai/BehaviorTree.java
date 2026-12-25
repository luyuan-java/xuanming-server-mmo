package com.game.common.combatai;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;

/**
 * 行为树：拓扑全进程共享一份（{@link TreeDef}），运行态只有每个实体自己的 {@link Blackboard}，与 C++
 * {@code combat_ai::BehaviorTreeDef} 同语义。
 *
 * <p>只有副本怪的战术树在用，所以只有它用到的四种节点，一次推进就出结论；C++ 那边的 RUNNING / Halt、并行与装饰节点没有生产调用方，不移植。
 */
public final class BehaviorTree {

    private BehaviorTree() {
    }

    public enum Status {
        SUCCESS,
        FAILURE
    }

    /** 整型键黑板，每个实体一份。 */
    public static final class Blackboard {
        private final Map<Integer, Long> entries = new HashMap<>();

        public void setLong(int key, long value) {
            entries.put(key, value);
        }

        public long getLongOr(int key, long fallback) {
            return entries.getOrDefault(key, fallback);
        }
    }

    /** 共享的只读树。 */
    public static final class TreeDef<C> {
        private final BiFunction<C, Blackboard, Status> root;

        private TreeDef(BiFunction<C, Blackboard, Status> root) {
            this.root = root;
        }

        public Status tick(C ctx, Blackboard blackboard) {
            return root.apply(ctx, blackboard);
        }
    }

    /** 自底向上构树：子节点只能引用已经加入的节点（否则 {@link IndexOutOfBoundsException}），所以不会成环。 */
    public static final class Builder<C> {
        private final List<BiFunction<C, Blackboard, Status>> nodes = new ArrayList<>();

        /** 依次执行，遇到失败就停并返回失败。 */
        public int sequence(int... children) {
            List<BiFunction<C, Blackboard, Status>> steps = resolve(children);
            return add((ctx, blackboard) -> {
                for (BiFunction<C, Blackboard, Status> step : steps) {
                    if (step.apply(ctx, blackboard) == Status.FAILURE) {
                        return Status.FAILURE;
                    }
                }
                return Status.SUCCESS;
            });
        }

        /** 每次推进都从头按优先级重选，第一个成功的分支生效。 */
        public int reactiveSelector(int... children) {
            List<BiFunction<C, Blackboard, Status>> branches = resolve(children);
            return add((ctx, blackboard) -> {
                for (BiFunction<C, Blackboard, Status> branch : branches) {
                    if (branch.apply(ctx, blackboard) == Status.SUCCESS) {
                        return Status.SUCCESS;
                    }
                }
                return Status.FAILURE;
            });
        }

        public int condition(BiPredicate<C, Blackboard> test) {
            Objects.requireNonNull(test, "test");
            return add((ctx, blackboard) -> test.test(ctx, blackboard) ? Status.SUCCESS : Status.FAILURE);
        }

        public int action(BiFunction<C, Blackboard, Status> run) {
            return add(Objects.requireNonNull(run, "run"));
        }

        public TreeDef<C> build(int root) {
            return new TreeDef<>(nodes.get(root));
        }

        private int add(BiFunction<C, Blackboard, Status> node) {
            nodes.add(node);
            return nodes.size() - 1;
        }

        private List<BiFunction<C, Blackboard, Status>> resolve(int... children) {
            List<BiFunction<C, Blackboard, Status>> resolved = new ArrayList<>(children.length);
            for (int child : children) {
                resolved.add(nodes.get(child));
            }
            return resolved;
        }
    }
}
