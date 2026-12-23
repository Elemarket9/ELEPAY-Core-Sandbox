package com.elepay.rails.iso8583;
import java.util.*;
import static com.elepay.rails.iso8583.Iso8583Codec.*;
final class BankFixture {
    static BankProfile profile(boolean hex,Framing framing) {
        Map<Integer,Field> fields = new HashMap<>();
        for (int[] f : new int[][]{{3,6},{4,12},{7,10},{11,6},{12,12},{24,3},{39,3},{49,3}})
            fields.put(f[0],new Field(f[1],0,true));
        for (int i : List.of(32,33,102,103)) fields.put(i,new Field(34,2,true));
        fields.put(37,new Field(12,0,false)); fields.put(48,new Field(999,3,false));
        return new BankProfile("test-edge",Map.of("TESTBANK","123456"),"GHS","936",fields,hex,framing,4096,
            op("1200","1210","230",Map.of(3,"300000",32,"123000"),Set.of("114")),
            op("1200","1210","240",Map.of(3,"400000",32,"123000",102,"11112222"),Set.of("119")),
            op("1200","1210","111",Map.of(3,"400000",32,"123000"),Set.of("119")),
            op("1804","1814","801",Map.of(),Set.of()),op("1804","1814","831",Map.of(),Set.of()),
            "P10","P15",Map.of("P02","TEST"));
    }
    static BankProfile.Operation op(String req,String res,String fn,Map<Integer,String> fields,Set<String> rejected) {
        return new BankProfile.Operation(req,res,fn,fields,Set.of("000"),rejected);
    }
    static Message response(Message request,BankProfile.Operation op,String action) {
        var fields = new HashMap<>(request.fields());
        fields.put(39,action);
        return new Message(op.responseMti(),fields);
    }
}
