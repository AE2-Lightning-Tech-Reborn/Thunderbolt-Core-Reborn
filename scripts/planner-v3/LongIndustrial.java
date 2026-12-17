package com.moakiee.thunderbolt.core.crafting.planner;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/** AWR industrial orders. See large-quantity.md for generation, proof and replay. */
public final class LongIndustrial {
    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("expected the generated dataset directory");
        System.out.println("kind items target ceiling request selected work probes hits missed cutoff gross initial micros");
        for (int seed : new int[]{17, 7919, 42683, 20261108}) for (int scale:new int[]{2,3,4}) {
            String name = "industrial-pack-s" + scale + "-seed" + seed;
            String prefix = Path.of(args[0], Integer.toString(seed), name).toString();
            try {
                new LongIndustrial().run(prefix);
            } catch (AssertionError e) {
                throw new AssertionError(name, e);
            }
        }
    }

    private int cases;

    private void run(String prefix) throws Exception {
        var input = AwrBench.readGraph(Path.of(prefix + ".bin"));
        var stock = AwrBench.readStock(Path.of(prefix + ".stock.power-cut.tsv"), input.nItems());
        var supplied = AwrBench.readStock(Path.of(prefix + ".stock.warehouse.tsv"), input.nItems());
        if (!supplied.entrySet().containsAll(stock.entrySet())) throw new AssertionError("stock mismatch");
        supplied.keySet().removeAll(stock.keySet());
        if (supplied.size() != 1) throw new AssertionError("expected one disconnected energy supply");
        int cell = supplied.keySet().iterator().next();
        var targets = new LinkedHashSet<Integer>();
        for (var query : AwrBench.readQueries(Path.of(prefix + ".targets.tsv"), input.nItems()))
            targets.add(query.target());
        if (targets.size() != 8) throw new AssertionError("incomplete target list");
        var builder = CraftGraph.<Integer>builder();
        input.recipes().forEach(builder::pattern);
        var base = builder.build().withAdditionalStock(stock);
        var power = prices(base, targets, cell);

        for (int target:targets) for (int ceiling : new int[]{17, 997, 4093}) {
            for (long request: new long[]{4194303L, Integer.MAX_VALUE, 1L<<32, 1L<<40,
                    1L<<50, 1L<<56, Sat.SAT, Long.MAX_VALUE}) {
                check(input, base, target, ceiling, request, Map.of(cell, power.get(target)*ceiling));
            }
        }
    }

    // Independent upper bound. Only the supply and prior end products have a positive
    // weight. All producing routes, including any side-output anchors, must respect it.
    private static Map<Integer, Long> prices(CraftGraph<Integer> graph, Set<Integer> targets, int supply) {
        if (!graph.patternsFor(supply).isEmpty() || graph.stock(supply) != 0) throw new AssertionError("supply");
        var weights = new HashMap<Integer, Long>();
        weights.put(supply, 1L);
        for (int key : targets) {
            if (graph.stock(key) != 0 || graph.patternsFor(key).isEmpty()) throw new AssertionError("target");
            long price = 0;
            for (var route : graph.patternsFor(key)) {
                long charge = 0;
                for (var slot : route.inputs()) charge = Math.addExact(charge,
                        Math.multiplyExact(slot.amount(), weights.getOrDefault(slot.key(), 0L)));
                long unit = charge / route.outputAmount();
                if (!route.byproducts().isEmpty() || charge % route.outputAmount() != 0 || unit <= 0
                        || price != 0 && price != unit) throw new AssertionError("no uniform charge for " + key);
                price = unit;
            }
            weights.put(key, price);
        }
        weights.remove(supply);
        return weights;
    }

    private void check(AwrBench.InputGraph input, CraftGraph<Integer> base, int target, int ceiling,
            long request, Map<Integer, Long> supplies) {
        var graph = base.withAdditionalStock(supplies);
        verify(input,graph,target,ceiling,ceiling,new CraftPlannerV3.Session<>());
        var session=new CraftPlannerV3.Session<Integer>();session.preparePartial(request);
        long start=System.nanoTime();
        var full=CraftPlannerV3.solve(graph,target,request,session);
        if(full.planning().plan().feasible())throw new AssertionError("false full");
        int work=full.searchWork(), cut=0;
        long crafted=0, cached=0, lost=0, gross=full.planning().plan().grossDemand().values().stream().mapToLong(Long::longValue).max().orElse(0);
        int attempts=1, hits=0;
        String trace=request+"-"+work;
        long maximum = session.maximumBelow(request);
        if (maximum > 0) {
            if (maximum != ceiling) throw new AssertionError("false maximum " + maximum + " expected " + ceiling);
            var witness = verify(input, graph, target, ceiling, ceiling, session);
            if (witness.searchWork() != 0) throw new AssertionError("maximum was not cached");
            crafted = maximum;
            attempts++;
            hits++;
        } else for(long bit=Long.highestOneBit(request);bit>0;bit/=2){
          long amount=crafted+bit;
          if(amount>=request)continue;
          var x=CraftPlannerV3.solve(graph,target,amount,session);
          work+=x.searchWork();
          var plan=x.planning().plan();attempts++;
          if(plan.feasible()){
            if(amount>ceiling || !plan.missing().isEmpty())throw new AssertionError("false hit");
            if(!"pass".equals(AwrBench.replay(input,AwrBench.physicalFirings(plan),plan.usedStock(),target,amount)))throw new AssertionError("invalid replay");
            crafted=amount;hits++;
          }else if(amount<=ceiling){
            if(x.status()==CraftPlannerV3.Status.PROVEN_INFEASIBLE)throw new AssertionError("wrong proof");
            lost++;
          }
          trace+=" "+amount+(plan.feasible()?"+":"-")+x.searchWork();
          if(work==CraftPlannerV2.DEFAULT_SEARCH_WORK_BUDGET&&cut==0)cut=attempts;
        }
        cached=session.certifiedAmountBelow(request);
        if(cached>ceiling || work>CraftPlannerV2.DEFAULT_SEARCH_WORK_BUDGET)throw new AssertionError();
        if(cached>0){
           var p=CraftPlannerV3.solve(graph,target,cached,session);
           if(!p.planning().plan().feasible()||p.searchWork()!=0)throw new AssertionError("cache");
        }
        long chosen=Math.max(crafted,cached);
        System.out.printf("order %d %d %d %d %d %d %d %d %d %d %d %d %d%n",input.nItems(),target+1,ceiling,request,chosen,work,attempts,hits,lost,cut,gross,full.searchWork(),(System.nanoTime()-start)/1000);
        if(chosen<ceiling&&cases<4){System.err.println("MISS "+(target+1)+" "+ceiling+" "+trace);cases++;}
    }
    private CraftPlannerV3.Result<Integer> verify(AwrBench.InputGraph input, CraftGraph<Integer> graph,
            int target, int amount, int ceiling, CraftPlannerV3.Session<Integer> session) {
        var result = CraftPlannerV3.solve(graph, target, amount, session);
        var plan = result.planning().plan();
        if (plan.feasible() != (amount <= ceiling) || plan.feasible() != (result.status() == CraftPlannerV3.Status.FEASIBLE))
            throw new AssertionError("amount=" + amount + " status=" + result.status() + " path=" + result.path());
        if (plan.feasible()) {
            if (!plan.supported() || !plan.missing().isEmpty()
                    || plan.firings().values().stream().anyMatch(n -> n <= 0)
                    || plan.usedStock().entrySet().stream().anyMatch(e -> e.getValue() < 0 || e.getValue() > graph.stock(e.getKey())))
                throw new AssertionError("invalid plan for " + amount);
            String replay = AwrBench.replay(input, AwrBench.physicalFirings(plan), plan.usedStock(), target, amount);
            if (!"pass".equals(replay)) throw new AssertionError("amount=" + amount + " replay=" + replay);
        }
        return result;
    }
}
