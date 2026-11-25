import net.bigtai.core.PQKey;
import net.bigtai.core.Address;
import net.bigtai.core.Utils;
import net.bigtai.params.MainNetParams;
public class KeyCheck {
  public static void main(String[] a) throws Exception {
    byte[] seed = Utils.HEX.decode(a[0].trim());
    PQKey k = PQKey.fromMLDSA(seed);
    System.out.println("pub=" + k.getPublicKeyAsHex());
    System.out.println("addr=" + Address.fromHash160(MainNetParams.get(), k.getPubKeyHash()).toBase58());
  }
}
