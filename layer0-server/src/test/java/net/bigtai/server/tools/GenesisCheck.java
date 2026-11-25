import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.MainNetParams;
public class GenesisCheck {
  public static void main(String[] a){
    System.out.println(UtilGeneseBlock.createGenesis(MainNetParams.get()).getHash());
  }
}
